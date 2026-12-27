package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.PreparedStatement

private object AgentUsers : Table("users") {
    val tenantId = text("tenant_id")
    val userId = text("user_id")
    val role = text("tenant_role")
    val deletingAt = instantWithTimeZone("deleting_at").nullable()
}

private object AgentTenants : Table("tenants") {
    val tenantId = text("tenant_id")
    val deletingAt = instantWithTimeZone("deleting_at").nullable()
}

/** Review against the caller's existing read snapshot without acquiring a membership lock. */
public fun JdbcTransaction.reviewAgentTarget(agentId: AgentId, action: AgentAction): AgentAccessDecision =
    (connection.connection as Connection).reviewAgentTarget(agentId, action, lock = false)

private fun UserContext.tenantWide(action: AgentAction): Boolean = when (reviewAgentAccess(this, action)) {
    AgentScope.None -> error("Agent access denied.")
    AgentScope.Self -> false
    AgentScope.Tenant -> true
}

/** @throws IllegalStateException if there is no caller or the action has no readable scope. */
public fun visibleAgents(action: AgentAction): Op<Boolean> = agentFilter(action, timeline = false)

// A running Turn keeps its initial role. Its owner's own timeline remains readable
// through a promotion or demotion, never through deletion or a change of tenant.
internal fun visibleTimeline(): Op<Boolean> = agentFilter(AgentAction.History, timeline = true)

private fun agentFilter(action: AgentAction, timeline: Boolean): Op<Boolean> {
    val caller = originalAgentCaller()
    val tenant = AgentsTable.tenantId eq caller.tenantId.value
    val self = AgentsTable.ownerUserId eq caller.userId.value
    val scope = if (caller.tenantWide(action)) tenant else tenant and self
    val sameRole = AgentUsers.role eq caller.role.name.lowercase()
    val currentRole = if (timeline) sameRole or self else sameRole
    val activeCaller = AgentUsers.innerJoin(AgentTenants, { tenantId }, { tenantId })
        .select(AgentUsers.userId).where {
            (AgentUsers.tenantId eq caller.tenantId.value) and (AgentUsers.userId eq caller.userId.value) and
                currentRole and AgentUsers.deletingAt.isNull() and
                AgentTenants.deletingAt.isNull()
        }
    return scope and exists(activeCaller) and exists(AgentUsers.select(AgentUsers.userId).where {
        (AgentUsers.tenantId eq AgentsTable.tenantId) and (AgentUsers.userId eq AgentsTable.ownerUserId) and
            AgentUsers.deletingAt.isNull()
    })
}

/** JDBC equivalent of [visibleAgents]. Use a trusted table alias or the empty string, then [bindAgentScope]. */
public fun agentScopeSql(alias: String): String = agentFilterSql(alias, timeline = false)

/** Single timeline only, mirroring [visibleTimeline]. */
internal fun timelineScopeSql(alias: String): String = agentFilterSql(alias, timeline = true)

private fun agentFilterSql(alias: String, timeline: Boolean): String {
    val prefix = if (alias.isEmpty()) "" else "$alias."
    val role = if (timeline) "(c.tenant_role = ? OR c.user_id = ${prefix}owner_user_id)" else "c.tenant_role = ?"
    return """${prefix}tenant_id = ? AND (${prefix}owner_user_id = ? OR ?)
        AND EXISTS (SELECT 1 FROM users c JOIN tenants t ON t.tenant_id = c.tenant_id
                    WHERE c.tenant_id = ? AND c.user_id = ? AND $role
                      AND c.deleting_at IS NULL AND t.deleting_at IS NULL)
        AND (${prefix}tenant_id, ${prefix}owner_user_id) IN (SELECT tenant_id, user_id FROM users WHERE deleting_at IS NULL)"""
}

/**
 * @return the first parameter index after the scope.
 * @throws IllegalStateException before execution if there is no caller or the action has no readable scope.
 */
public fun PreparedStatement.bindAgentScope(start: Int, action: AgentAction): Int {
    val caller = originalAgentCaller()
    val tenantWide = caller.tenantWide(action)
    setString(start, caller.tenantId.value)
    setString(start + 1, caller.userId.value)
    setBoolean(start + 2, tenantWide)
    setString(start + 3, caller.tenantId.value)
    setString(start + 4, caller.userId.value)
    setString(start + 5, caller.role.name.lowercase())
    return start + 6
}
