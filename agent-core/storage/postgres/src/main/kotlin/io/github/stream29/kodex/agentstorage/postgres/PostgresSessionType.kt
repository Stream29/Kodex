package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

public typealias PostgresSessionType = AgentSessionType

public fun UpdateBuilder<*>.initializeSessionType(parentAgentId: AgentId?, owner: UserContext) {
    this[AgentsTable.tenantId] = owner.tenantId.value
    this[AgentsTable.ownerUserId] = owner.userId.value
    this[AgentsTable.sessionType] =
        if (parentAgentId == null) PostgresSessionType.Active.wireName else PostgresSessionType.Subagent.wireName
}

/** Caller holds the tree lock and then the root row lock in this transaction. */
public fun JdbcTransaction.archiveActiveRoot(rootAgentId: AgentId, now: Instant): Instant? =
    (connection.connection as Connection).prepareStatement(
        """
        UPDATE agents SET session_type = 'Root.Archived', archived_at = ?
        WHERE agent_id = ? AND session_type = 'Root.Active'
          AND NOT EXISTS (SELECT 1 FROM schedules WHERE root_agent_id = agents.agent_id)
        RETURNING archived_at
        """.trimIndent(),
    ).use { stmt ->
        stmt.setObject(1, OffsetDateTime.ofInstant(now.normalizeToPostgresMicros().toJavaInstant(), ZoneOffset.UTC))
        stmt.setInt(2, rootAgentId.value)
        stmt.executeQuery().use { rs ->
            if (rs.next()) {
                hintCatalogAfterCommit(CatalogHintKeys.rootLifecycle(rootAgentId, 'a', 'r'))
                rs.getObject(1, OffsetDateTime::class.java).toInstant().toKotlinInstant()
            } else {
                null
            }
        }
    }

public fun JdbcTransaction.refreshScheduleSessionTypeInTx(agentId: AgentId) {
    val jdbc = connection.connection as Connection
    val (oldType, newType) = jdbc.prepareStatement(
        """
        WITH old AS (
            SELECT agent_id, session_type FROM agents
            WHERE agent_id = ? AND session_type IN ('Root.Active', 'Root.Scheduled')
        )
        UPDATE agents a
        SET session_type = CASE
            WHEN EXISTS (SELECT 1 FROM schedules WHERE root_agent_id = a.agent_id) THEN 'Root.Scheduled'
            ELSE 'Root.Active' END
        FROM old
        WHERE a.agent_id = old.agent_id
        RETURNING old.session_type, a.session_type
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "Schedule target $agentId is not an active or scheduled session." }
            rs.getString(1) to rs.getString(2)
        }
    }
    if (oldType != newType) {
        val fromCode = CatalogHintKeys.lifecycleCode(PostgresSessionType.fromWireName(oldType))
        val toCode = CatalogHintKeys.lifecycleCode(PostgresSessionType.fromWireName(newType))
        if (fromCode != null && toCode != null) {
            hintCatalogAfterCommit(CatalogHintKeys.rootLifecycle(agentId, fromCode, toCode))
        }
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
    (connection.connection as Connection).unarchiveAgentIfArchived(agentId).also { changed ->
        if (changed) hintCatalogAfterCommit(CatalogHintKeys.rootLifecycle(agentId, 'r', 'a'))
    }
