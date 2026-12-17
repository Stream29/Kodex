package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.projectAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import java.sql.Connection
import java.sql.ResultSet

private val stateHistoryTypes = AgentCommitType.StateHistoryTypes.joinToString { "'${it.wireName}'" }

/** Select `agent_state.*` alongside the caller's columns, then read with [agentState]. */
public fun agentStateJoinSql(agentIdSql: String, throughIndexSql: String = "2147483647"): String = """
    LEFT JOIN LATERAL (
        SELECT h.id AS state_id, h.commit_index AS state_index, h.created_at AS state_at,
               h.type AS state_type,
               CASE WHEN h.type IN ('error', 'turn_aborted', 'agent_completed', 'compaction_replay', 'summary_compaction')
                    THEN h.payload_json END AS state_payload,
               p.commit_index AS pending_index, p.payload_json AS pending_payload
        FROM (VALUES (1)) anchor(id)
        LEFT JOIN LATERAL (
            SELECT id, commit_index, created_at, type, payload_json
            FROM agent_commits
            WHERE agent_id = $agentIdSql AND commit_index <= ($throughIndexSql)
              AND type IN ($stateHistoryTypes)
            ORDER BY commit_index DESC, ordinal DESC LIMIT 1
        ) h ON TRUE
        LEFT JOIN LATERAL (
            SELECT commit_index, payload_json
            FROM agent_commits
            WHERE agent_id = $agentIdSql AND commit_index <= ($throughIndexSql)
              AND type = 'unstable_snapshot'
            ORDER BY commit_index DESC, ordinal DESC LIMIT 1
        ) p ON TRUE
    ) agent_state ON TRUE
""".trimIndent()

public fun ResultSet.agentState(): AgentState {
    val type = getString("state_type")?.let(AgentCommitType::fromWireName)
    val pending = getString("pending_payload")?.let {
        (AgentCommitType.UnstableSnapshot.decodePayloadJson(it) as UnstableSnapshot).events
    }
    return projectAgentState(
        stateType = type,
        stateIndex = getInt("state_index").let { if (wasNull()) -1 else it },
        pendingIndex = getInt("pending_index").let { if (wasNull()) -1 else it },
        pending = pending.orEmpty(),
    ) { checkNotNull(type).decodePayloadJson(getString("state_payload")) }.state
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

internal inline fun <T> Connection.readAgentStateRow(agentId: AgentId, read: ResultSet.() -> T): T? =
    prepareStatement(
        "SELECT agent_state.* FROM agents a ${agentStateJoinSql("a.agent_id")} WHERE a.agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rows -> if (rows.next()) rows.read() else null }
    }

public fun Connection.readAgentState(agentId: AgentId): AgentState? = readAgentStateRow(agentId) { agentState() }
