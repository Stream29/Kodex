package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.projectAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.identity.AgentAction
import java.sql.Connection
import java.sql.ResultSet

/** Select `agent_state.*` alongside the caller's columns, then read with [agentState]. */
public fun agentStateJoinSql(agentIdSql: String, throughIndexSql: String = "9223372036854775807"): String =
    "LEFT JOIN LATERAL agent_history_position($agentIdSql, ($throughIndexSql)) agent_state ON TRUE"

internal fun ResultSet.effectivePending(): List<PendingRecord> =
    getString("pending_payload")?.let {
        (CommitType.SnapshotPendingTools.decodePayloadJson(it) as Snapshot.PendingTools).items
    }.orEmpty()

public fun ResultSet.agentState(): AgentState {
    val type = getString("state_type")?.let(CommitType::fromWireName)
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
            """SELECT a.agent_id, agent_state.* FROM agents a ${agentStateJoinSql("a.agent_id")}
               WHERE a.agent_id = ANY(?) AND ${agentScopeSql("a")}""",
        ).use { stmt ->
            stmt.setArray(1, ids)
            stmt.bindAgentScope(2, AgentAction.History)
            stmt.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(AgentId(rows.getInt(1)), rows.agentState()) }
            }
        }
    } finally {
        ids.free()
    }
}

internal inline fun <T> Connection.readAgentStateRow(
    agentId: AgentId, throughIndex: Long = Long.MAX_VALUE, read: ResultSet.() -> T,
): T? =
    prepareStatement(
        """SELECT agent_state.* FROM agents a ${agentStateJoinSql("a.agent_id", "?")}
           WHERE a.agent_id = ? AND ${timelineScopeSql("a")}""",
    ).use { stmt ->
        stmt.setLong(1, throughIndex)
        stmt.setInt(2, agentId.value)
        stmt.bindAgentScope(3, AgentAction.History)
        stmt.executeQuery().use { rows -> if (rows.next()) rows.read() else null }
    }

public fun Connection.readAgentState(agentId: AgentId): AgentState? = readAgentStateRow(agentId) { agentState() }

public data class AgentHistoryBoundary(
    public val stateType: CommitType?,
    public val pending: List<PendingRecord>,
)

/** Reads the effective state commit type and pending snapshot at or before [throughIndex]. */
public fun Connection.readAgentHistoryBoundary(
    agentId: AgentId,
    throughIndex: Long = Long.MAX_VALUE,
): AgentHistoryBoundary? = readAgentStateRow(agentId, throughIndex) {
    AgentHistoryBoundary(
        stateType = getString("state_type")?.let(CommitType::fromWireName),
        pending = effectivePending(),
    )
}
