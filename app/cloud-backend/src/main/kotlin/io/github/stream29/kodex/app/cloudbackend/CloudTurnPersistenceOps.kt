package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentstorage.postgres.stopAgentTurnIfLeaseMatches
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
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
import java.sql.Connection

private val turnPersistenceLogger = KotlinLogging.logger {}
private val NonMainTrackWireTypes: Array<String> = AgentCommitType.NonMainTrackTypes.map { it.wireName }.toTypedArray()

private fun ExecutionFrontierKind.toWatchdogAgentPhase(): WatchdogAgentPhase = when (this) {
    ExecutionFrontierKind.Empty,
    ExecutionFrontierKind.AssistantFinal,
    ExecutionFrontierKind.AwaitPending,
    ExecutionFrontierKind.Compacted,
    ExecutionFrontierKind.Error,
    -> WatchdogAgentPhase.Parked

    ExecutionFrontierKind.ToolPending -> WatchdogAgentPhase.ToolPending

    ExecutionFrontierKind.UserMessage,
    ExecutionFrontierKind.AssistantCommentary,
    ExecutionFrontierKind.ToolCompleted,
    -> WatchdogAgentPhase.NeedsResume
}

internal suspend fun readCloudAgentFrontier(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): TimelineHead? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    return database.suspendTransaction(dispatcher) {
        val row = AgentsTable
            .select(AgentsTable.cacheNonce, latestExpr)
            .where { AgentsTable.agentId eq agentId.value }
            .singleOrNull() ?: return@suspendTransaction null
        TimelineHead(
            revertClock = RevertClock(row[AgentsTable.cacheNonce]),
            headIndex = row[latestExpr] ?: -1,
        )
    }
}

/**
 * Performs a pure-read inspection of [agentId] directly against PostgreSQL using materialized
 * `agents.frontier_kind` and `agents.last_error_turn_clock` without loading a resident session.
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
            SELECT a.cache_nonce,
                   a.turn_clock,
                   a.frontier_kind,
                   a.last_error_turn_clock,
                   (
                       SELECT max(c.commit_index)
                       FROM agent_commits c
                       WHERE c.agent_id = a.agent_id
                         AND NOT (c.type = ANY(?))
                   ) AS main_track_index
            FROM agents a
            WHERE a.agent_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, nonMainTrack)
            statement.setInt(2, agentId.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@suspendTransaction null
                val cacheNonce = RevertClock(rows.getLong(1))
                val turnClock = TurnClock(rows.getLong(2))
                val frontierKind = ExecutionFrontierKind.fromWireName(rows.getString(3))
                val rawErrorClock = rows.getLong(4)
                val lastErrorTurnClock = if (rows.wasNull()) null else TurnClock(rawErrorClock)
                val rawMainIndex = rows.getInt(5)
                val mainTrackIndex = if (rows.wasNull()) -1 else rawMainIndex
                val frontier = MainTrackFrontier(cacheNonce, turnClock, mainTrackIndex)
                TurnAgentSnapshot(
                    frontier = frontier,
                    phase = frontierKind.toWatchdogAgentPhase(),
                    isError = frontierKind.isError,
                    lastErrorTurnClock = lastErrorTurnClock,
                )
            }
        }
    } finally {
        nonMainTrack.free()
    }
}

/**
 * Watchdog pre-step (§四.2): atomically seals `stopped_through = turn_clock, active_lease_id = NULL`
 * and emits `Stopped(agent, turn_clock)` in PostgreSQL iff `active_lease_id` matches [entry]'s
 * expired lease, returning the consistent durable [TurnAgentSnapshot] (with [TurnAgentSnapshot.sealedTurnClock]
 * when PG sealed a turn whose clock was not yet bound in Redis). Returns `null` if the agent does not exist.
 */
public suspend fun sealAndInspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    entry: WatchdogEntry,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): TurnAgentSnapshot? {
    val barrier = withContext(dispatcher) {
        database.stopAgentTurnIfLeaseMatches(
            agentId = entry.agentId,
            expectedLeaseId = entry.expiredTurn?.leaseId?.value,
        )
    } ?: return null
    return TurnAgentSnapshot(
        frontier = MainTrackFrontier(
            revertClock = barrier.revertClock,
            turnClock = barrier.turnClock,
            mainTrackIndex = barrier.mainTrackIndex,
        ),
        phase = barrier.frontierKind.toWatchdogAgentPhase(),
        isError = barrier.frontierKind.isError,
        lastErrorTurnClock = barrier.lastErrorTurnClock,
        sealedTurnClock = barrier.sealedTurnClock,
    )
}

internal suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    turnScope: CoroutineScope,
    configureControlExecutor: (KodexAgentSession) -> Unit = {},
) {
    try {
        turnStore.clearPendingWakeup(agentId)
        if (turnStore.getTurnState(agentId) != TurnState.NotActive) return
        // A wakeup is a notification, not an implicit Resume; inspect raw entries so corrupted heads still get isolated.
        if (turnStore.listRawControlsWithVersion(agentId).entries.isEmpty()) return
        val runtime = if (sessionRepository is PostgresKodexSessionRepository) {
            sessionRepository.newRuntime(agentId)
        } else {
            sessionRepository.openAgent(agentId)?.also(configureControlExecutor)?.runtime
        } ?: return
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
