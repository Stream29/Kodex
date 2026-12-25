package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.postgres.AgentTxLockPort
import io.github.stream29.kodex.identity.currentUser
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

public object PostgresAgentTransactions : AgentTxLockPort {
    override fun isAcpRunner(tx: JdbcTransaction, agent: AgentId, expectedTurn: TurnClock?): Boolean? {
        val turnCheck = if (expectedTurn == null) "" else " AND turn_open AND turn_clock = ?"
        return (tx.connection.connection as Connection).prepareStatement(
            """SELECT provider_config->>'type' = 'acp'$turnCheck FROM agents a
               JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id
               WHERE agent_id = ? AND a.tenant_id = ? AND u.deleting_at IS NULL""",
        ).use { stmt ->
            if (expectedTurn != null) stmt.setLong(1, expectedTurn.value)
            stmt.setInt(if (expectedTurn == null) 1 else 2, agent.value)
            stmt.setString(if (expectedTurn == null) 2 else 3, currentUser().tenantId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getBoolean(1) else null }
        }
    }

    override fun isPendingSubagentAsk(tx: JdbcTransaction, parent: AgentId, event: StableSubagentAskEvent): Boolean =
        (tx.connection.connection as Connection).isPendingSubagentAsk(parent, event)

    override fun allocateTerminalSequence(tx: JdbcTransaction, creator: AgentId): Long {
        val jdbc = tx.connection.connection as Connection
        return jdbc.prepareStatement(
            """
            UPDATE agents SET terminal_session_clock = terminal_session_clock + 1
            WHERE agent_id = ? AND terminal_session_clock < 9223372036854775807
            RETURNING terminal_session_clock
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, creator.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) throw DynamicEventException(
                    DynamicEventErrorCode.GenerationExhausted, "Agent $creator terminal sequence is exhausted.",
                )
                rs.getLong(1)
            }
        }
    }
}
