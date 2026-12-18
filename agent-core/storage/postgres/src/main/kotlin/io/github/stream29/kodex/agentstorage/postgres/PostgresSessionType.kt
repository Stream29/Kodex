package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

public typealias PostgresSessionType = AgentSessionType

public fun Connection.unarchiveAgentIfArchived(agentId: AgentId): Boolean =
    prepareStatement(
        "UPDATE agents SET session_type = 'Root.Active', archived_at = NULL WHERE agent_id = ? AND session_type = 'Root.Archived'",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeUpdate() != 0
    }

public fun JdbcTransaction.unarchiveAgentIfArchived(agentId: AgentId): Boolean =
    (connection.connection as Connection).unarchiveAgentIfArchived(agentId)
