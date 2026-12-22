package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.postgres.AgentTxLockPort
import io.github.stream29.kodex.eventbus.postgres.LockedAgentMetadata
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

public object PostgresAgentTransactions : AgentTxLockPort {
    override fun lockSingleAgentInTree(tx: JdbcTransaction, agent: AgentId): LockedAgentMetadata? = tx.lockSingleAgentInTree(agent)
    override fun latestAsks(tx: JdbcTransaction, agent: AgentId): List<AskUserEntry> = latestAskUserEntries(agent.value)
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

    override fun currentEpoch(tx: JdbcTransaction, agent: AgentId): RevertClock? =
        (tx.connection.connection as Connection).prepareStatement("SELECT revert_clock FROM agents WHERE agent_id = ?").use { stmt ->
            stmt.setInt(1, agent.value)
            stmt.executeQuery().use { rs ->
                if (rs.next()) RevertClock(rs.getLong(1)) else null
            }
        }
}
