package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.time.Instant

public enum class PostgresSessionType(public val wireName: String) {
    Subagent("Subagent"),
    Active("Root.Active"),
    Scheduled("Root.Scheduled"),
    Archived("Root.Archived");

    public fun rootLifecycle(archivedAt: Instant?): SessionLifecycle = when (this) {
        Active -> SessionLifecycle.Active
        Scheduled -> SessionLifecycle.Scheduled
        Archived -> SessionLifecycle.Archived(checkNotNull(archivedAt))
        Subagent -> error("A subagent has no root lifecycle")
    }

    public companion object {
        public fun fromWireName(wireName: String): PostgresSessionType = entries.first { it.wireName == wireName }
    }
}

public fun Connection.unarchiveAgentIfArchived(agentId: AgentId): Boolean =
    prepareStatement(
        "UPDATE agents SET session_type = 'Root.Active', archived_at = NULL WHERE agent_id = ? AND session_type = 'Root.Archived'",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeUpdate() != 0
    }

public fun JdbcTransaction.unarchiveAgentIfArchived(agentId: AgentId): Boolean =
    (connection.connection as Connection).unarchiveAgentIfArchived(agentId)
