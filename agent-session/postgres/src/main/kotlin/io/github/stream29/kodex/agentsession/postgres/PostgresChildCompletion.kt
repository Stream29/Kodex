package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

internal fun JdbcTransaction.enqueueChildCompletion(parent: AgentId, child: AgentId) {
    val jdbc = connection.connection as Connection
    val parentEpoch = jdbc.prepareStatement("SELECT cache_nonce FROM agents WHERE agent_id = ?").use {
        it.setInt(1, parent.value)
        it.executeQuery().use { rows ->
            check(rows.next()) { "Parent $parent disappeared while completing $child." }
            RevertClock(rows.getLong(1))
        }
    }
    enqueueTurnWakeup(parent, TurnControl.Steer(
        "agent:${child.value}:completed", parentEpoch, listOf(StableSubagentCompletedEvent(child)),
    ))
}

internal fun JdbcTransaction.enqueueTurnWakeup(agent: AgentId, command: TurnControl) {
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
