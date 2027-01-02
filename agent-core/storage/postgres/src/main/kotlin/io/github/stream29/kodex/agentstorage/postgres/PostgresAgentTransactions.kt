package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.postgres.AgentTxLockPort
import io.github.stream29.kodex.identity.AgentAction
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.util.WeakHashMap

public object PostgresAgentTransactions : AgentTxLockPort {
    private val projectionSinkLock: Any = Any()
    private val projectionSinks: WeakHashMap<PostgresDatabase, AgentProjectionWriteSink> = WeakHashMap()

    /**
     * Binds the single same-connection [AgentProjectionWriteSink] for [database] (typically backed
     * by upper-layer `:agent-session-postgres` `ProjectionTransactionChanges` + `appendProjectionBatch`).
     * Rejects duplicate bindings and never installs a no-op fallback.
     */
    public fun bindProjectionWriteSink(
        database: PostgresDatabase,
        sink: AgentProjectionWriteSink,
    ): AutoCloseable {
        synchronized(projectionSinkLock) {
            check(database !in projectionSinks) {
                "PostgresDatabase(schema=${database.schema}) already has a bound AgentProjectionWriteSink."
            }
            projectionSinks[database] = sink
        }
        return AutoCloseable {
            synchronized(projectionSinkLock) {
                if (projectionSinks[database] === sink) {
                    projectionSinks.remove(database)
                }
            }
        }
    }

    /** Returns the bound [AgentProjectionWriteSink] for [database], or `null` if none is registered. */
    public fun projectionWriteSinkOrNull(database: PostgresDatabase): AgentProjectionWriteSink? =
        synchronized(projectionSinkLock) { projectionSinks[database] }

    /**
     * Resolves [explicitSink] or the database-level [AgentProjectionWriteSink], failing closed when
     * no transactional sink is bound so durable mutations can never commit without journal delivery.
     */
    public fun requireProjectionWriteSink(
        database: PostgresDatabase,
        explicitSink: AgentProjectionWriteSink? = null,
    ): AgentProjectionWriteSink =
        explicitSink ?: projectionWriteSinkOrNull(database) ?: throw IllegalStateException(
            "No AgentProjectionWriteSink is bound for PostgresDatabase(schema=${database.schema}); " +
                "refusing to commit durable projection change without transactional journal flush.",
        )

    public fun captureAgentDurableSnapshot(tx: JdbcTransaction, agentId: AgentId): AgentDurableSnapshot =
        tx.captureAgentDurableSnapshot(agentId)

    public fun settleAgentDurableProjection(
        tx: JdbcTransaction,
        agentId: AgentId,
        before: AgentDurableSnapshot?,
        initialCreation: Boolean = false,
    ): AgentProjectionDelta? = tx.settleAgentDurableProjectionInTx(
        agentId = agentId,
        before = before,
        initialCreation = initialCreation,
    )

    public fun settleAndDispatchAgentProjection(
        database: PostgresDatabase,
        tx: JdbcTransaction,
        agentId: AgentId,
        before: AgentDurableSnapshot?,
        initialCreation: Boolean = false,
        explicitSink: AgentProjectionWriteSink? = null,
    ): AgentProjectionDelta? = tx.settleAndDispatchAgentProjectionInTx(
        database = database,
        agentId = agentId,
        before = before,
        initialCreation = initialCreation,
        explicitSink = explicitSink,
    )

    override fun isAcpRunner(tx: JdbcTransaction, agent: AgentId, expectedTurn: TurnClock?): Boolean? {
        val turnCheck = if (expectedTurn == null) "" else " AND turn_status <> 'parked' AND turn_clock = ?"
        return (tx.connection.connection as Connection).prepareStatement(
            """SELECT provider_config->>'type' = 'acp'$turnCheck FROM agents a
               WHERE a.agent_id = ? AND ${agentScopeSql("a")}""",
        ).use { stmt ->
            if (expectedTurn != null) stmt.setLong(1, expectedTurn.value)
            stmt.setInt(if (expectedTurn == null) 1 else 2, agent.value)
            stmt.bindAgentScope(if (expectedTurn == null) 2 else 3, AgentAction.Observe)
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
