package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession

internal object PostgresAgentRecords {
    fun requireRoot(session: PostgresSqlSession, rootAgentId: AgentId): StoredAgent {
        val record = get(session, rootAgentId)
        require(record != null && record.parentAgentId == null) {
            if (record == null) "Session $rootAgentId does not exist."
            else "Agent $rootAgentId is a child agent, not a root Session."
        }
        return record
    }

    fun lockAgent(session: PostgresSqlSession, agentId: AgentId): Boolean =
        session.query("SELECT cache_nonce FROM agents WHERE agent_id = ? FOR UPDATE", listOf(agentId.value)).isNotEmpty()

    fun idsInSession(session: PostgresSqlSession, rootAgentId: AgentId): List<AgentId> = session.query(
        "SELECT agent_id FROM agents WHERE root_agent_id = ?",
        listOf(rootAgentId.value),
    ).map { it[0].toAgentId() }

    fun get(session: PostgresSqlSession, agentId: AgentId): StoredAgent? = session.query(
        "SELECT agent_id, root_agent_id, parent_agent_id, completed FROM agents WHERE agent_id = ?",
        listOf(agentId.value),
    ).singleOrNull()?.toAgentRecord()

    fun createRoot(
        session: PostgresSqlSession,
        environmentId: String = DefaultSessionEnvironmentId,
    ): AgentId {
        val nextId = session.query(
            """
            WITH next_id AS (
                SELECT nextval(pg_get_serial_sequence('agents', 'agent_id'))::integer AS id
            )
            INSERT INTO agents (agent_id, root_agent_id, parent_agent_id)
            SELECT id, id, NULL FROM next_id
            RETURNING agent_id
            """.trimIndent(),
        ).single()[0].toAgentId()
        session.execute(
            "INSERT INTO session_catalog_view (root_agent_id, environment_id) VALUES (?, ?)",
            listOf(nextId.value, environmentId),
        )
        return nextId
    }

    fun archiveRoot(session: PostgresSqlSession, rootAgentId: AgentId, archived: Boolean): Boolean {
        val updated = session.execute(
            "UPDATE agents SET completed = ? WHERE agent_id = ? AND parent_agent_id IS NULL AND completed <> ?",
            listOf(archived, rootAgentId.value, archived),
        )
        return updated != 0
    }

    fun createChild(session: PostgresSqlSession, parentAgentId: AgentId): StoredAgent {
        require(lockAgent(session, parentAgentId)) { "Parent Agent $parentAgentId does not exist." }
        val row = session.query(
            """
            INSERT INTO agents (root_agent_id, parent_agent_id)
            SELECT root_agent_id, agent_id FROM agents WHERE agent_id = ?
            RETURNING agent_id, root_agent_id, parent_agent_id, completed
            """.trimIndent(),
            listOf(parentAgentId.value),
        ).singleOrNull()
        return requireNotNull(row) { "Parent Agent $parentAgentId does not exist." }.toAgentRecord()
    }

    fun discardUninitializedChild(session: PostgresSqlSession, agentId: AgentId): AgentId? {
        if (!lockAgent(session, agentId)) return null
        return session.query(
            """
            DELETE FROM agents AS target
            WHERE target.agent_id = ? AND target.parent_agent_id IS NOT NULL AND target.completed = FALSE
                AND NOT EXISTS (SELECT 1 FROM agent_commits AS c WHERE c.agent_id = target.agent_id)
                AND NOT EXISTS (SELECT 1 FROM agents AS child WHERE child.parent_agent_id = target.agent_id)
            RETURNING root_agent_id
            """.trimIndent(),
            listOf(agentId.value),
        ).singleOrNull()?.get(0)?.toAgentId()
    }

    fun markChildCompleted(session: PostgresSqlSession, agentId: AgentId): AgentId? {
        if (!lockAgent(session, agentId)) return null
        return session.query(
            """
            UPDATE agents SET completed = TRUE
            WHERE agent_id = ? AND parent_agent_id IS NOT NULL AND completed = FALSE
            RETURNING parent_agent_id
            """.trimIndent(),
            listOf(agentId.value),
        ).singleOrNull()?.get(0)?.toAgentId()
    }
}

private fun Any?.toAgentId(): AgentId = AgentId((this as Number).toInt())

private fun List<Any?>.toAgentRecord(): StoredAgent = StoredAgent(
    agentId = this[0].toAgentId(),
    rootAgentId = this[1].toAgentId(),
    parentAgentId = this[2]?.toAgentId(),
    completed = this[3] as Boolean,
)
