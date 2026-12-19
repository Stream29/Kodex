package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.eventbus.contract.*
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import io.github.stream29.kodex.eventbus.postgres.*
import kotlin.time.Instant

public object PostgresAgentTransactions : AgentTxLockPort {
    override fun lookupRootAgentId(tx: JdbcTransaction, agent: AgentId): AgentId? = tx.lookupRootAgentId(agent)
    override fun lookupRootAgentIds(tx: JdbcTransaction, agents: Collection<AgentId>): Map<AgentId, AgentId> =
        tx.lookupRootAgentIds(agents)
    override fun acquireSessionTreeLocks(tx: JdbcTransaction, locks: Map<AgentId, TreeLockMode>): Unit =
        tx.acquireSessionTreeLocks(locks)
    override fun lockAgentsAscending(tx: JdbcTransaction, locks: Map<AgentId, RowLockMode>): Map<AgentId, LockedAgentMetadata> =
        tx.lockAgentsAscending(locks)
    override fun lockSingleAgentInTree(tx: JdbcTransaction, agent: AgentId): LockedAgentMetadata? = tx.lockSingleAgentInTree(agent)
    override fun latestAsks(tx: JdbcTransaction, agent: AgentId): List<AskUserEntry> = latestAskUserEntries(agent.value)
    override fun completion(tx: JdbcTransaction, agent: LockedAgentMetadata): Pair<Instant, DynamicEventRecordPayload>? =
        tx.waitConnection.readEffectiveCompletion(agent.agentId)?.let { it.createdAt to it.waitPayload(agent) }
    override fun isPendingSubagentAsk(tx: JdbcTransaction, parent: AgentId, event: StableSubagentAskEvent): Boolean =
        tx.waitConnection.isPendingSubagentAsk(parent, event)
    override fun cancelDisconnectedAsk(tx: JdbcTransaction, schema: String, agent: LockedAgentMetadata, ask: AskId): TimelineHead? =
        tx.cancelDisconnectedAsk(schema, agent, ask)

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
        tx.waitConnection.prepareStatement("SELECT revert_clock FROM agents WHERE agent_id = ?").use { stmt ->
            stmt.setInt(1, agent.value)
            stmt.executeQuery().use { rs ->
                if (rs.next()) RevertClock(rs.getLong(1)) else null
            }
        }

    override fun requireHostTurn(tx: JdbcTransaction, agentId: AgentId, epoch: RevertClock, turnClock: TurnClock) {
        tx.waitConnection.prepareStatement(
            "SELECT 1 FROM agents WHERE agent_id = ? AND revert_clock = ? AND turn_clock = ?",
        ).use {
            it.setInt(1, agentId.value)
            it.setLong(2, epoch.value)
            it.setLong(3, turnClock.value)
            if (!it.executeQuery().use { rs -> rs.next() }) {
                throw DynamicEventException(DynamicEventErrorCode.StaleGeneration, "ACP host turn or history no longer matches.")
            }
        }
    }

    override val currentStopQuery: String = """
        SELECT 1 FROM agents a
        WHERE a.agent_id::text = split_part(d.event_id, ':', 2)
          AND d.event_id = format('agent:%s:stopped:%s', a.agent_id, a.turn_clock)
    """.trimIndent()
}
