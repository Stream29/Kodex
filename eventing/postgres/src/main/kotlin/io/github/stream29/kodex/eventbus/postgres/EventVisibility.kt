package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.parseDynamicEventIdOrNull
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.reviewAgentAccess
import java.sql.Connection
import java.sql.PreparedStatement

internal fun DynamicEventId.sourceAgent(): AgentId? = when (this) {
    is DynamicEventId.Completed -> agent
    is DynamicEventId.Resolved -> agent
    is DynamicEventId.Stopped -> agent
    is DynamicEventId.Exited -> ref.parseAgentAddressOrNull()?.agentId?.let(::AgentId)
}

// The listener and retained reads use this same predicate in the statement that touches the event.
internal val VISIBLE_EVENT_SOURCES: String = eventSources("""
    LEFT JOIN pending_events exit ON requested.id LIKE 'terminal:%'
        AND exit.event_id = requested.id AND exit.tenant_id = caller.tenant_id
""")

private val frozenEventSources: String = eventSources("""
    LEFT JOIN unnest(?::text[], ?::text[]) AS exit(event_id, terminal_environment_id)
        ON requested.id LIKE 'terminal:%' AND exit.event_id = requested.id
""")

private fun eventSources(terminalJoin: String): String = """
    SELECT requested.id, caller.tenant_id, caller.user_id, requested.tenant_scope, e.environment_id
    FROM (SELECT *, ?::boolean AS tenant_scope FROM unnest(?::text[], ?::integer[]) AS ids(id, source_id)) requested
    JOIN users caller ON caller.user_id = ? AND caller.tenant_id = ?
        AND caller.tenant_role = ? AND caller.deleting_at IS NULL
    LEFT JOIN agents a ON a.agent_id = requested.source_id AND a.tenant_id = caller.tenant_id
    LEFT JOIN users owner ON (owner.user_id, owner.tenant_id) = (a.owner_user_id, a.tenant_id)
        AND owner.deleting_at IS NULL
    $terminalJoin
    LEFT JOIN cloud_environments e ON e.environment_id = exit.terminal_environment_id AND e.tenant_id = caller.tenant_id
        AND e.revoked_at IS NULL AND (e.owner_kind = 'tenant' OR (e.owner_kind = 'user' AND e.user_id = caller.user_id))
    WHERE (requested.source_id IS NULL OR (owner.user_id IS NOT NULL AND
        (owner.user_id = caller.user_id OR requested.tenant_scope)))
      AND (requested.id NOT LIKE 'terminal:%' OR e.environment_id IS NOT NULL)
"""

internal fun PreparedStatement.bindEventSources(ids: Collection<String>, caller: UserContext): Boolean {
    val scope = reviewAgentAccess(caller, AgentAction.Observe)
    if (scope == AgentScope.None) return false
    val sources = buildMap<String, Int?> {
        for (id in ids) {
            val target = parseDynamicEventIdOrNull(id) ?: continue
            val source = target.sourceAgent()
            // Legacy opaque refs do not prove that a terminal was independent.
            if (source != null || target is DynamicEventId.Exited && target.ref.value.startsWith("cli:")) {
                put(id, source?.value)
            }
        }
    }
    if (sources.isEmpty()) return false
    setBoolean(1, scope == AgentScope.Tenant)
    setObject(2, sources.keys.toTypedArray())
    setObject(3, sources.values.toTypedArray())
    setString(4, caller.userId.value)
    setString(5, caller.tenantId.value)
    setString(6, caller.role.name.lowercase())
    return true
}

/** Resolve sources, not occurrences: a completion may expire or be replaced while its result is frozen. */
public fun Connection.visibleEventIds(ids: Collection<String>, caller: UserContext): Set<String> {
    if (ids.isEmpty()) return emptySet()
    return prepareStatement(VISIBLE_EVENT_SOURCES).use { stmt ->
        if (!stmt.bindEventSources(ids, caller)) return emptySet()
        stmt.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString(1)) } }
    }
}

/** Match each frozen ID with its own trusted environment, even when two waits share an address. */
public fun Connection.visibleFrozenEventSources(
    sources: Set<Pair<String, String?>>,
    caller: UserContext,
): Set<Pair<String, String?>> {
    if (sources.isEmpty()) return emptySet()
    return prepareStatement(frozenEventSources).use { stmt ->
        if (!stmt.bindEventSources(sources.map { it.first }, caller)) return emptySet()
        stmt.setObject(7, sources.map { it.first }.toTypedArray())
        stmt.setObject(8, sources.map { it.second }.toTypedArray())
        stmt.executeQuery().use { rows ->
            buildSet { while (rows.next()) add(rows.getString(1) to rows.getString(5)) }
        }
    }
}
