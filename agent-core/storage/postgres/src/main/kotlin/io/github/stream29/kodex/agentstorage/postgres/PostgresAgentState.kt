package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.projectAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import java.sql.Connection
import java.sql.ResultSet

/** Select `agent_state.*` alongside the caller's columns, then read with [agentState]. */
public fun agentStateJoinSql(agentIdSql: String, throughIndexSql: String = "2147483647"): String =
    "LEFT JOIN LATERAL agent_history_position($agentIdSql, ($throughIndexSql)) agent_state ON TRUE"

internal fun ResultSet.effectivePending(): List<PendingRecord> =
    getString("pending_payload")?.let {
        (AgentCommitType.UnstableSnapshot.decodePayloadJson(it) as UnstableSnapshot).events
    }.orEmpty()

public fun ResultSet.agentState(): AgentState {
    val type = getString("state_type")?.let(AgentCommitType::fromWireName)
    return projectAgentState(type, effectivePending()) {
        checkNotNull(type).decodePayloadJson(getString("state_payload"))
    }
}

/** One statement and one snapshot for all requested Agents. Missing ids are absent, not Empty. */
public fun Connection.readAgentStates(agentIds: Collection<AgentId>): Map<AgentId, AgentState> {
    if (agentIds.isEmpty()) return emptyMap()
    val ids = createArrayOf("integer", agentIds.map { it.value }.toTypedArray())
    try {
        return prepareStatement(
            "SELECT a.agent_id, agent_state.* FROM agents a ${agentStateJoinSql("a.agent_id")} WHERE a.agent_id = ANY(?)",
        ).use { stmt ->
            stmt.setArray(1, ids)
            stmt.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(AgentId(rows.getInt(1)), rows.agentState()) }
            }
        }
    } finally {
        ids.free()
    }
}

internal inline fun <T> Connection.readAgentStateRow(
    agentId: AgentId, throughIndex: Int = Int.MAX_VALUE, read: ResultSet.() -> T,
): T? =
    prepareStatement(
        "SELECT agent_state.* FROM agents a ${agentStateJoinSql("a.agent_id", "?")} WHERE a.agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, throughIndex)
        stmt.setInt(2, agentId.value)
        stmt.executeQuery().use { rows -> if (rows.next()) rows.read() else null }
    }

public fun Connection.readAgentState(agentId: AgentId): AgentState? = readAgentStateRow(agentId) { agentState() }
