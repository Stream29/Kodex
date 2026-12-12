package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant

public data class PostgresAgentCompletion(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
    public val askUsersCancelled: Boolean,
)

/** Locks child before parent; the writer owns the transaction and post-commit publication. */
public fun JdbcTransaction.markAgentCompletedInTransaction(
    agentId: AgentId,
    outcome: AgentCompletionOutcome,
    reason: String?,
    timestamp: Instant = Clock.System.now(),
): PostgresAgentCompletion? {
    val jdbc = connection.connection as Connection
    val (parent, existing) = jdbc.prepareStatement(
        "SELECT parent_agent_id, completion_status FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
    ).use {
        it.setInt(1, agentId.value)
        it.executeQuery().use { rows ->
            if (!rows.next()) return null
            val parent = rows.getInt(1).let { if (rows.wasNull()) null else AgentId(it) }
            parent to rows.getString(2)?.let(AgentCompletionOutcome::fromWireName)
        }
    }
    if (existing == null) {
        jdbc.prepareStatement("UPDATE agents SET completion_status = ? WHERE agent_id = ?").use {
            it.setString(1, outcome.wireName)
            it.setInt(2, agentId.value)
            check(it.executeUpdate() == 1)
        }
        if (parent != null) {
            val epoch = jdbc.prepareStatement(
                "SELECT cache_nonce, completion_status FROM agents WHERE agent_id = ? FOR NO KEY UPDATE",
            ).use {
                it.setInt(1, parent.value)
                it.executeQuery().use { rows ->
                    if (rows.next() && rows.getString(2) == null) RevertClock(rows.getLong(1)) else null
                }
            }
            if (epoch != null) enqueueAgentTurnWakeup(parent, TurnControl.Steer(
                "agent:${agentId.value}:completed:${UUID.randomUUID()}",
                epoch,
                listOf(StableSubagentCompletedEvent(agentId, outcome, reason)),
            ))
        }
    }
    jdbc.prepareStatement("DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id LIKE 'await-timeout:%'").use {
        it.setInt(1, agentId.value)
        it.executeUpdate()
    }
    val cancelled = cancelPendingAskUsersInTransaction(agentId, AskUserCancellationReason.AgentCompleted, timestamp)
    return PostgresAgentCompletion(existing ?: outcome, existing == null, cancelled.isNotEmpty())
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
