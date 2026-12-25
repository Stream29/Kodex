package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.SQLException

/** Allocates an address in the creator's namespace, independently of the recipient of exit notifications. */
public fun JdbcTransaction.allocateTerminalRef(agents: AgentTxLockPort, schema: String, creator: AgentId? = null): EnvironmentTerminalRef {
    if (creator == null) {
        val ref = EnvironmentTerminalRef.forCli(nextNonCyclicSequence(schema, "terminal_ref_seq"))
        // A CLI address has no agent from which a future listener could prove its tenant.
        PostgresEventLedger(this, schema).lockRowForEmission(DynamicEventId.Exited(ref).encode())
        return ref
    }
    return EnvironmentTerminalRef.forAgent(creator.value, agents.allocateTerminalSequence(this, creator))
}

private fun JdbcTransaction.nextNonCyclicSequence(schema: String, sequenceName: String): Long {
    val jdbc = connection.connection as Connection
    val qualified = "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(sequenceName)}"
    return try {
        jdbc.prepareStatement("SELECT pg_catalog.nextval(?::regclass)").use { stmt ->
            stmt.setString(1, qualified)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                rs.getLong(1)
            }
        }
    } catch (error: SQLException) {
        if (error.sqlState == "2200H") {
            throw DynamicEventException(
                DynamicEventErrorCode.GenerationExhausted,
                "Sequence '$qualified' is exhausted.",
            )
        }
        throw error
    }
}
