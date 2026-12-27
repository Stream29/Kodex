package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AgentWriteDenied
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

public fun tenantAgent(id: AgentId): Op<Boolean> =
    (AgentsTable.agentId eq id.value) and visibleTimeline()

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
            UserContext(UserId(rows.getString(1)), TenantId(rows.getString(2)), tenantRole(rows.getString(3)))
        }
    }
}

internal fun tenantRole(value: String): TenantRole = when (value) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> error("Invalid tenant role")
}

/** Lock the original caller and target owner until commit, before any tree or Agent lock. */
public fun JdbcTransaction.lockAgentAccess(agentId: AgentId, action: AgentAction): UserContext? =
    (connection.connection as Connection).lockAgentAccess(agentId, action)

/** Same fence for queue admission on the connection that spans the Redis operation. */
public fun Connection.lockAgentAccess(agentId: AgentId, action: AgentAction): UserContext? {
    check(!autoCommit) { "Agent admission requires a transaction." }
    return (reviewAgentTarget(agentId, action, lock = true) as? AgentAccessDecision.Allowed)?.owner
}

/** @throws AgentWriteDenied if the allocating user's membership or role has changed. */
public fun JdbcTransaction.lockActiveUser() {
    val user = originalAgentCaller()
    (connection.connection as Connection).prepareStatement(
        """SELECT u.tenant_role FROM users u JOIN tenants t ON t.tenant_id = u.tenant_id
           WHERE u.user_id = ? AND u.tenant_id = ? AND u.deleting_at IS NULL AND t.deleting_at IS NULL
           FOR SHARE OF u""",
    ).use { stmt ->
        stmt.setString(1, user.userId.value)
        stmt.setString(2, user.tenantId.value)
        stmt.executeQuery().use {
            if (!it.next() || tenantRole(it.getString(1)) != user.role) throw AgentWriteDenied()
        }
    }
}
