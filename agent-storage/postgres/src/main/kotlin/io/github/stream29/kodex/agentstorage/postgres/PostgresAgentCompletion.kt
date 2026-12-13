package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public data class PostgresAgentCompletion(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
)

/**
 * Marks a subagent completed (`Open -> Success/Failure`) and records its direct-parent
 * notification obligation without touching running turns, pending tools, await deadlines, or
 * AskUser entries. Rejects root Sessions (`parent_agent_id IS NULL`). Locks child before parent;
 * the writer owns the transaction and post-commit publication.
 */
@OptIn(ExperimentalUuidApi::class)
public fun JdbcTransaction.markAgentCompletedInTransaction(
    agentId: AgentId,
    outcome: AgentCompletionOutcome,
    reason: String?,
): PostgresAgentCompletion? {
    val jdbc = connection.connection as Connection
    val (parent, existing) = jdbc.prepareStatement(
        "SELECT parent_agent_id, completion_status FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
    ).use {
        it.setInt(1, agentId.value)
        it.executeQuery().use { rows ->
            if (!rows.next()) return null
            val parent = rows.getInt(1).let { id -> if (rows.wasNull()) null else AgentId(id) }
            val existing = rows.getString(2)?.let(AgentCompletionOutcome::fromWireName)
            parent to existing
        }
    }
    requireNotNull(parent) {
        "Root Session $agentId cannot be completed; use session archive instead."
    }
    if (existing == null) {
        jdbc.prepareStatement("UPDATE agents SET completion_status = ? WHERE agent_id = ?").use {
            it.setString(1, outcome.wireName)
            it.setInt(2, agentId.value)
            check(it.executeUpdate() == 1)
        }
        val epoch = jdbc.prepareStatement(
            "SELECT cache_nonce FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
        ).use {
            it.setInt(1, parent.value)
            it.executeQuery().use { rows ->
                if (rows.next()) RevertClock(rows.getLong(1)) else null
            }
        }
        if (epoch != null) {
            enqueueAgentTurnWakeup(
                parent,
                TurnControl.Steer(
                    "agent:${agentId.value}:completed:${Uuid.generateV7()}",
                    epoch,
                    listOf(StableSubagentCompletedEvent(agentId, outcome, reason)),
                ),
            )
        }
    }
    return PostgresAgentCompletion(existing ?: outcome, existing == null)
}

/**
 * Clears `completion_status` on a completed subagent inside the caller's JDBC transaction.
 * Returns `true` iff the subagent transitioned to open. Root Sessions (`parent_agent_id IS NULL`)
 * are never modified by this helper.
 */
public fun Connection.reopenAgentInTransaction(agentId: AgentId): Boolean =
    prepareStatement(
        "UPDATE agents SET completion_status = NULL WHERE agent_id = ? AND parent_agent_id IS NOT NULL AND completion_status IS NOT NULL",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeUpdate() != 0
    }

/**
 * Clears `completion_status` on a completed subagent inside the caller's transaction.
 * Returns `true` iff the subagent transitioned to open.
 */
public fun JdbcTransaction.reopenAgentInTransaction(agentId: AgentId): Boolean =
    (connection.connection as Connection).reopenAgentInTransaction(agentId)

/**
 * Advances a root session's catalog `updated_at` timestamp after an index-only commit
 * (such as `event_subagent_created`) without recomputing frontier projections or clearing
 * `agents.last_error_turn_clock`.
 */
public fun JdbcTransaction.touchSessionCatalogTimestamp(rootAgentId: AgentId, timestamp: Instant) {
    val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId.value }) {
        it[SessionsTable.updatedAt] = timestamp
    }
    check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
}

public fun JdbcTransaction.enqueueAgentTurnWakeup(agent: AgentId, command: TurnControl) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
    ).use {
        it.setInt(1, agent.value)
        it.setString(2, command.commandId)
        it.setString(3, TurnControlJson.encodeToString(TurnControl.serializer(), command))
        it.executeUpdate()
    }
    exec("SELECT pg_notify(?, '')", args = listOf(TextColumnType() to outboxReadyChannel(jdbc.schema)))
}
