package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxEntry
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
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
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection

private val turnPersistenceLogger = KotlinLogging.logger {}
private val NonMainTrackWireTypes: Array<String> = AgentCommitType.NonMainTrackTypes.map { it.wireName }.toTypedArray()

private data class AgentOutboxPrecheckRow(
    val completionStatus: String?,
    val cacheNonce: Long,
    val frontierKind: ExecutionFrontierKind,
)

/**
 * Relay transactional outbox payloads into the idempotent Turn queue using the caller's already-held
 * JDBC [connection] for pre-checks so single-connection pools can never deadlock on nested borrows.
 */
internal suspend fun deliverCloudEventWakeup(
    connection: Connection,
    entry: WakeupOutboxEntry,
    turnStore: TurnStore,
) {
    val control = TurnControlJson.decodeFromJsonElement(TurnControl.serializer(), entry.payload)
    check(control.commandId == entry.commandId) { "Outbox control identity does not match its row." }
    val row = connection.prepareStatement(
        """
        SELECT completion_status, cache_nonce, frontier_kind
        FROM agents
        WHERE agent_id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setInt(1, entry.agentId.value)
        statement.executeQuery().use { rs ->
            if (!rs.next()) return
            AgentOutboxPrecheckRow(
                completionStatus = rs.getString(1),
                cacheNonce = rs.getLong(2),
                frontierKind = ExecutionFrontierKind.fromWireName(rs.getString(3)),
            )
        }
    }
    if (control is TurnControl.AwaitTimeout) {
        if (row.completionStatus != null) return
        val epoch = control.targetEpoch
        if (row.cacheNonce != epoch.value) return
        if (row.frontierKind != ExecutionFrontierKind.AwaitPending &&
            row.frontierKind != ExecutionFrontierKind.ToolPending
        ) return
        val latestUnstableJson = connection.prepareStatement(
            """
            SELECT payload_json
            FROM agent_commits
            WHERE agent_id = ? AND type = ?
            ORDER BY commit_index DESC, ordinal DESC
            LIMIT 1
            """.trimIndent(),
        ).use { statement ->
            statement.setInt(1, entry.agentId.value)
            statement.setString(2, AgentCommitType.UnstableSnapshot.wireName)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: return
        val snapshot = AgentCommitType.UnstableSnapshot.decodePayloadJson(latestUnstableJson) as UnstableSnapshot
        val hasTargetAwait = snapshot.events.any { it is PendingAwaitRecord && it.callId == control.callId }
        if (!hasTargetAwait) return
    }
    val requiresOpenAgent = when (control) {
        is TurnControl.ClearPending -> false // Completion cleanup must reach even an already completed Agent.
        is TurnControl.AwaitTimeout -> true
        is TurnControl.Steer -> control.events.any { event ->
            event !is StableUserMessage && event !is StableScheduleEvent
        }
        else -> false
    }
    if (requiresOpenAgent && row.completionStatus != null) return
    val admission = turnStore.enqueueControl(entry.agentId, control, ControlDeduplicationScope.System)
    check(admission.isAccepted) {
        "Conflicting wakeup outbox command ${entry.commandId}."
    }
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
                val phase = when (frontierKind) {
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
                TurnAgentSnapshot(
                    frontier = frontier,
                    phase = phase,
                    isError = frontierKind.isError,
                    lastErrorTurnClock = lastErrorTurnClock,
                )
            }
        }
    } finally {
        nonMainTrack.free()
    }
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
        // A wakeup is a notification, not an implicit Resume.
        if (turnStore.listControlsWithVersion(agentId).commands.isEmpty()) return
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
            if (failure == null || failure is TurnAlreadyActiveException) {
                handoff.complete(Unit)
            } else if (!handoff.completeExceptionally(failure) && failure !is CancellationException) {
                // The lease now owns recovery; a turn failure cannot change the wakeup disposition.
                turnPersistenceLogger.warn(failure) { "Wakeup-driven Turn failed after lease handoff for agent=${agentId.value}." }
            }
        }
        handoff.await()
    } catch (cancellation: CancellationException) {
        currentCoroutineContext().ensureActive()
        // The worker treats cancellation as business Stop. Before handoff, leave the wakeup pending instead.
        throw IllegalStateException("Wakeup cancelled before lease handoff for agent=${agentId.value}.", cancellation)
    }
}
