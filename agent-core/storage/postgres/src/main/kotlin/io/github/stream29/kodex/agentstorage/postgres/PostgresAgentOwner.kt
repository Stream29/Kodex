package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

public fun tenantAgent(id: AgentId): Op<Boolean> =
    (AgentsTable.agentId eq id.value) and (AgentsTable.tenantId eq currentUser().tenantId.value)

/** Workers resolve the execution principal from the target, never from the submitter. */
public suspend fun PostgresDatabase.activeAgentOwner(agentId: AgentId): UserContext? =
    suspendTransaction { activeAgentOwner(agentId, lock = false) }

/** Acquire the admission fence before the tree lock, in the same order as member removal. */
public fun JdbcTransaction.activeAgentOwner(agentId: AgentId, lock: Boolean = false): UserContext? =
    (connection.connection as Connection).activeAgentOwner(agentId, lock)

public fun Connection.activeAgentOwner(agentId: AgentId, lock: Boolean): UserContext? {
    val tenant = currentUserOrNull()?.tenantId
    val tenantClause = if (tenant == null) "" else " AND a.tenant_id = ?"
    val fence = if (lock) " FOR SHARE OF u" else ""
    return prepareStatement(
        """SELECT u.user_id, u.tenant_id, u.tenant_role FROM agents a
           JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id
           WHERE a.agent_id = ? AND u.deleting_at IS NULL$tenantClause$fence""",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        if (tenant != null) stmt.setString(2, tenant.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) return null
            UserContext(UserId(rows.getString(1)), TenantId(rows.getString(2)), when (rows.getString(3)) {
                "owner" -> TenantRole.Owner
                "admin" -> TenantRole.Admin
                "member" -> TenantRole.Member
                else -> error("Invalid tenant role")
            })
        }
    }
}

public fun JdbcTransaction.lockActiveUser(user: UserContext) {
    (connection.connection as Connection).prepareStatement(
        "SELECT 1 FROM users WHERE user_id = ? AND tenant_id = ? AND deleting_at IS NULL FOR SHARE",
    ).use { stmt ->
        stmt.setString(1, user.userId.value)
        stmt.setString(2, user.tenantId.value)
        stmt.executeQuery().use { check(it.next()) { "User is unavailable." } }
    }
}
