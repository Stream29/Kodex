package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.TurnReportedFailures
import io.github.stream29.kodex.agentruntime.contract.isResumePausedAt
import io.github.stream29.kodex.agentruntime.contract.wakesWithoutControls
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PhysicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.tenantAgent
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.physicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStopWithHead
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.eventbus.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import java.sql.Connection
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.select

private val turnPersistenceLogger = KotlinLogging.logger {}
private val NonMainTrackWireTypes = CommitType.NonMainTrackCommitTypes.map { it.wireName }.toTypedArray()

private fun AgentState.toWatchdogAgentPhase(): WatchdogAgentPhase = when (this) {
    AgentState.Empty, is AgentState.Completed -> WatchdogAgentPhase.Parked
    is AgentState.AwaitPending -> if (hasImmediateOutcome) WatchdogAgentPhase.AwaitPendingImmediate else WatchdogAgentPhase.Parked
    is AgentState.ToolPending -> WatchdogAgentPhase.ToolPending
    AgentState.UserMessage, AgentState.AssistantCommentary, AgentState.ToolCompleted -> WatchdogAgentPhase.NeedsResume
    AgentState.Resuming -> WatchdogAgentPhase.Resuming
}

public suspend fun readCloudAgentFrontier(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): TimelineHead? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    return database.suspendTransaction(dispatcher) {
        val row = AgentsTable
            .select(AgentsTable.revertClock, latestExpr)
            .where { tenantAgent(agentId) }
            .singleOrNull() ?: return@suspendTransaction null
        TimelineHead(
            revertClock = RevertClock(row[AgentsTable.revertClock]),
            headIndex = row[latestExpr] ?: 0L,
        )
    }
}

/**
 * Reads the same-snapshot physical retention classification (active `owner`, `revert_clock`, and
 * durable [io.github.stream29.kodex.agentstate.contract.AgentState] via `agentStateJoinSql`) for
 * one orphaned non-empty managed-retention candidate using an independent short primary-pool query.
 */
public suspend fun inspectManagedRetentionAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): PhysicalAgentSnapshot = database.physicalAgentSnapshot(agentId, dispatcher)

/**
 * Reads the current frontier and history for [agentId] without loading a resident session.
 * Returns `null` if [agentId] does not exist.
 */
public suspend fun inspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): TurnAgentSnapshot? = inspectSnapshot(database, agentId, dispatcher, null)

private suspend fun inspectSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher,
    drainFrontier: MainTrackFrontier?,
): TurnAgentSnapshot? = database.suspendTransaction(dispatcher) {
    val jdbc = connection.connection as Connection
    val nonMainTrack = jdbc.createArrayOf("text", NonMainTrackWireTypes)
    try {
        jdbc.prepareStatement(
            """
            SELECT a.revert_clock,
                   a.turn_clock,
                   (
                       SELECT max(c.commit_index)
                       FROM agent_commits c
                       WHERE c.agent_id = a.agent_id
                         AND NOT (c.commit_type = ANY(?))
                   ) AS main_track_index,
                   a.turn_open,
                   (
                       SELECT (s.payload ->> 'paused_through')::bigint
                       FROM agent_commits s
                       WHERE s.agent_id = a.agent_id
                         AND s.commit_type = 'Snapshot.LlmSettings'
                       ORDER BY s.commit_index DESC, s.part_index DESC
                       LIMIT 1
                   ) AS paused_through,
                   agent_state.*
            FROM agents a
            JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id AND u.deleting_at IS NULL
            ${agentStateJoinSql("a.agent_id")}
            WHERE a.agent_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, nonMainTrack)
            statement.setInt(2, agentId.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@suspendTransaction null
                val revertClock = RevertClock(rows.getLong(1))
                val turnClock = TurnClock(rows.getLong(2))
                val state = rows.agentState()
                val mainTrackIndex = rows.getLong(3)
                val stateCommitIndex = rows.getLong("state_index").takeUnless { rows.wasNull() }
                val pausedThrough = rows.getLong("paused_through").takeUnless { rows.wasNull() }
                val paused = isResumePausedAt(stateCommitIndex, pausedThrough)
                val frontier = MainTrackFrontier(revertClock, turnClock, mainTrackIndex)
                // Only suppress synthetic recovery. Watchdog still hands off every queued control.
                val parkedDrain = drainFrontier == frontier && !rows.getBoolean("turn_open") &&
                    state !is AgentState.ToolPending && !state.wakesWithoutControls(stateCommitIndex, pausedThrough)
                TurnAgentSnapshot(
                    frontier = frontier,
                    phase = if (parkedDrain) WatchdogAgentPhase.Parked else state.toWatchdogAgentPhase(),
                    isError = state is AgentState.Completed.Failure,
                    paused = paused,
                )
            }
        }
    } finally {
        nonMainTrack.free()
    }
}

/**
 * Inspects a Watchdog claim. Without a work boundary, wait for any in-flight beginTurn
 * before checking that the expired lease still owns the issued clock.
 */
public suspend fun inspectClaimedPostgresAgentSnapshot(
    database: PostgresDatabase,
    entry: WatchdogEntry,
    turnStore: TurnStore,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
): TurnAgentSnapshot? {
    val expired = entry.expiredTurn
    val clock = expired?.turnClock
    if (expired != null && clock != null && clock.value > 0L && expired.workBoundary == null) {
        val open = database.suspendTransactionRetryingDrift(dispatcher) {
            val locked = lockSingleAgentInTree(entry.agentId)
            locked != null && locked.turnClock == clock && locked.turnOpen
        }
        if (!open) return inspectPostgresAgentSnapshot(database, entry.agentId, dispatcher)
        val recovery = turnStore.inspectTurnRecoveryState(entry.agentId)
        val retained = recovery.retainedState
        if (recovery.liveTurn != null || !recovery.hasActiveClaim ||
            retained?.leaseId != expired.leaseId || retained.turnClock != clock
        ) return inspectPostgresAgentSnapshot(database, entry.agentId, dispatcher)
    }
    return sealAndInspectPostgresAgentSnapshot(database, entry, dispatcher, onTurnSettled)
}

/**
 * Only for callers that have established ownership of any positive clock to seal.
 * Watchdog claims must go through [inspectClaimedPostgresAgentSnapshot].
 */
public suspend fun sealAndInspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    entry: WatchdogEntry,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
): TurnAgentSnapshot? {
    val clock = entry.expiredTurn?.turnClock
    if (clock != null && clock.value > 0L) {
        val settlement = withContext(dispatcher) { database.settleAgentStopWithHead(entry.agentId, clock) }
        if (settlement.withdrawnAcpNativeAsks && settlement.updatedHead != null && onTurnSettled != null) {
            try {
                onTurnSettled(entry.agentId, settlement)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (handoff: StorageHandoff) {
                throw handoff
            } catch (failure: Exception) {
                turnPersistenceLogger.warn(failure) {
                    "Failed to publish ACP ask withdrawal after Watchdog turn settlement for agent=${entry.agentId.value}."
                }
            }
        }
    }
    val drain = entry.expiredTurn?.takeIf { it.turnClock == null && it.phase == TurnPhase.Running }
        ?.geminiDrainFrontier
    return inspectSnapshot(database, entry.agentId, dispatcher, drain)
}

/**
 * Mutually-exclusive root Turn registration boundary for wakeup handoff.
 * Rejects late launches once drain begins without holding any lock across suspending I/O.
 */
public fun interface CloudTurnLauncher {
    public fun launchRootTurn(
        turnScope: CoroutineScope,
        context: CoroutineContext,
        block: suspend CoroutineScope.() -> Unit,
    ): Deferred<Unit>
}

public suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    turnScope: CoroutineScope,
    turnLauncher: CloudTurnLauncher? = null,
    onStorageHandoff: () -> Unit = {},
) {
    try {
        turnStore.clearWakeup(agentId)
        val recovery = turnStore.inspectTurnRecoveryState(agentId)
        if (recovery.liveTurn != null) return
        // A released Stop is work even when no control was queued.
        val controlsEmpty = try {
            turnStore.listRawControlsWithVersion(agentId).entries.isEmpty()
        } catch (_: TurnAgentDeletedException) {
            return
        }
        if (recovery.retainedState?.phase !is TurnPhase.Cancelling && controlsEmpty) {
            val shouldWake = sessionRepository.withAgentReadSnapshot(agentId) {
                val head = storage.currentHead()
                val pos = storage.getStateAndPendingAt(head.revertClock, head.headIndex)
                val settings = if (head.headIndex > 0L) storage.getSettingsAtOrNull(head.headIndex) else null
                pos.state.wakesWithoutControls(pos.stateCommit?.commitIndex, settings?.pausedThrough)
            } ?: return
            if (!shouldWake) return
        }
        val runtime = sessionRepository.newRuntime(agentId) ?: return
        val handoff = CompletableDeferred<Unit>()
        val reportedFailures = TurnReportedFailures()
        // turnScope outlives the wakeup handler; carry the worker's principal across the handoff.
        val turnContext = CoroutineName("cloud-turn-agent-${agentId.value}") + reportedFailures + userContextElement(currentUser())
        val turn = if (turnLauncher != null) {
            turnLauncher.launchRootTurn(turnScope, turnContext) {
                runtime.drainControls(onLeaseAcquired = { handoff.complete(Unit) })
            }
        } else {
            turnScope.async(turnContext) {
                runtime.drainControls(onLeaseAcquired = { handoff.complete(Unit) })
            }
        }
        turn.invokeOnCompletion { failure ->
            when {
                failure == null || failure is TurnAlreadyActiveException -> handoff.complete(Unit)
                failure is StorageHandoff -> {
                    // Close worker admission both before and after lease handoff; before handoff, fail
                    // the pending handoff exceptionally so TurnWakeup returns false and leaves the PEL entry.
                    runCatching { onStorageHandoff() }
                    handoff.completeExceptionally(failure)
                }
                failure is TurnRecoveryPendingException -> {
                    // Never treat pending Watchdog recovery as TurnAlreadyActiveException: fail handoff so the
                    // wakeup stays pending until Watchdog / unclosed-turn recovery completes.
                    handoff.completeExceptionally(failure)
                }
                !handoff.completeExceptionally(failure) && failure !is CancellationException -> {
                    // The lease now owns recovery; a turn failure cannot change the wakeup disposition.
                    if (reportedFailures.isReported(failure)) {
                        turnPersistenceLogger.debug(failure) {
                            "Wakeup-driven Turn failed after lease handoff for agent=${agentId.value} (already logged by runtime)."
                        }
                    } else {
                        turnPersistenceLogger.warn(failure) {
                            "Wakeup-driven Turn failed after lease handoff for agent=${agentId.value}."
                        }
                    }
                }
            }
        }
        handoff.await()
    } catch (cancellation: CancellationException) {
        currentCoroutineContext().ensureActive()
        // The worker treats cancellation as business Stop. Before handoff, leave the wakeup pending instead.
        throw IllegalStateException("Wakeup cancelled before lease handoff for agent=${agentId.value}.", cancellation)
    }
}
