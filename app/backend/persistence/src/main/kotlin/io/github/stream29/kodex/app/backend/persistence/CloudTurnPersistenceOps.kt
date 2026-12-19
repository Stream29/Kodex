package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStop
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import java.sql.Connection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val turnPersistenceLogger = KotlinLogging.logger {}
private val NonMainTrackWireTypes: Array<String> = AgentCommitType.NonMainTrackTypes.map { it.wireName }.toTypedArray()

private fun AgentState.toWatchdogAgentPhase(): WatchdogAgentPhase = when (this) {
    AgentState.Empty, is AgentState.Completed, is AgentState.AwaitPending -> WatchdogAgentPhase.Parked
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
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull() ?: return@suspendTransaction null
        TimelineHead(
            revertClock = RevertClock(row[AgentsTable.revertClock]),
            headIndex = row[latestExpr] ?: -1,
        )
    }
}

/**
 * Reads the current frontier and history for [agentId] without loading a resident session.
 * Returns `null` if [agentId] does not exist.
 */
public suspend fun inspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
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
                         AND NOT (c.type = ANY(?))
                   ) AS main_track_index, agent_state.*
            FROM agents a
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
                val rawMainIndex = rows.getInt(3)
                val mainTrackIndex = if (rows.wasNull()) -1 else rawMainIndex
                val frontier = MainTrackFrontier(revertClock, turnClock, mainTrackIndex)
                TurnAgentSnapshot(
                    frontier = frontier,
                    phase = state.toWatchdogAgentPhase(),
                    isError = state is AgentState.Completed.Failure,
                    stateError = rows.getString("state_payload")
                        ?.takeIf { rows.getString("state_type") == AgentCommitType.Error.wireName }
                        ?.let { AgentCommitType.Error.decodePayloadJson(it) as StableError },
                )
            }
        }
    } finally {
        nonMainTrack.free()
    }
}

/**
 * The runtime records the proposed turn clock in Redis before issuing it in PostgreSQL.
 * Seal only that exact issued clock: an unbound lease must not settle the previous Turn.
 */
public suspend fun sealAndInspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    entry: WatchdogEntry,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): TurnAgentSnapshot? {
    val clock = entry.expiredTurn?.turnClock
    if (clock != null && clock.value > 0L) {
        withContext(dispatcher) { database.settleAgentStop(entry.agentId, clock) }
    }
    return inspectPostgresAgentSnapshot(database, entry.agentId, dispatcher)
}

public suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    turnScope: CoroutineScope,
) {
    try {
        turnStore.clearPendingWakeup(agentId)
        if (turnStore.getTurnState(agentId) != TurnState.NotActive) return
        // A wakeup is not an implicit Resume. With no raw entries, only committed Resuming is work.
        if (turnStore.listRawControlsWithVersion(agentId).entries.isEmpty() &&
            sessionRepository.readAgentState(agentId) != AgentState.Resuming
        ) return
        val runtime = sessionRepository.newRuntime(agentId) ?: return
        val handoff = CompletableDeferred<Unit>()
        val turn = turnScope.async(CoroutineName("cloud-turn-agent-${agentId.value}")) {
            runtime.drainControls(onLeaseAcquired = { handoff.complete(Unit) })
        }
        turn.invokeOnCompletion { failure ->
            when {
                failure == null || failure is TurnAlreadyActiveException -> handoff.complete(Unit)
                failure is TurnRecoveryPendingException -> {
                    // Never treat pending Watchdog recovery as TurnAlreadyActiveException: fail handoff so the
                    // wakeup stays pending until Watchdog / unclosed-turn recovery completes.
                    handoff.completeExceptionally(failure)
                }
                !handoff.completeExceptionally(failure) && failure !is CancellationException -> {
                    // The lease now owns recovery; a turn failure cannot change the wakeup disposition.
                    turnPersistenceLogger.warn(failure) { "Wakeup-driven Turn failed after lease handoff for agent=${agentId.value}." }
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
