package io.github.stream29.kodex.agentstorage.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision.Allowed
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision.Denied
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import java.sql.Connection

private val accessLogger = KotlinLogging.logger {}

/** Read both principals in one statement snapshot. Workers use [activeAgentOwner] instead. */
public suspend fun PostgresDatabase.reviewAgentTarget(agentId: AgentId, action: AgentAction): AgentAccessDecision =
    suspendTransaction { (connection.connection as Connection).reviewAgentTarget(agentId, action, lock = false) }

internal fun Connection.reviewAgentTarget(agentId: AgentId, action: AgentAction, lock: Boolean): AgentAccessDecision {
    val caller = originalAgentCaller()
    // One row for self, two for a peer. Match the membership writer's ORDER BY, not JVM string order.
    val fence = if (lock) " FOR SHARE OF u" else ""
    var owner: UserContext? = null
    var callerActive = false
    prepareStatement(
        """SELECT a.owner_user_id, u.user_id, u.tenant_role
           FROM agents a
           JOIN tenants t ON t.tenant_id = a.tenant_id AND t.deleting_at IS NULL
           JOIN users u ON u.tenant_id = a.tenant_id AND u.user_id IN (?, a.owner_user_id)
           WHERE a.agent_id = ? AND a.tenant_id = ? AND u.deleting_at IS NULL
           ORDER BY u.user_id$fence""",
    ).use { stmt ->
        stmt.setString(1, caller.userId.value)
        stmt.setInt(2, agentId.value)
        stmt.setString(3, caller.tenantId.value)
        stmt.executeQuery().use { rows ->
            while (rows.next()) {
                val user = UserContext(UserId(rows.getString(2)), caller.tenantId, tenantRole(rows.getString(3)))
                if (user == caller) callerActive = true
                if (user.userId.value == rows.getString(1)) owner = user
            }
        }
    }
    val target = owner
    val executor = currentUser()
    val decision = when {
        target == null -> Denied.MissingTarget
        !callerActive || executor.tenantId != caller.tenantId -> Denied.CallerChanged
        lock && executor != caller && executor != target -> Denied.CallerChanged
        !caller.canAccessAgent(target, action) -> Denied.OutsideScope
        else -> Allowed(caller, target)
    }
    accessLogger.debug {
        "Agent access lock=$lock caller=${caller.userId} tenant=${caller.tenantId} role=${caller.role} " +
            "action=$action scope=${reviewAgentAccess(caller, action)} target=$agentId owner=${target?.userId} " +
            "decision=${decision as? Denied ?: "allowed"}"
    }
    return decision
}
