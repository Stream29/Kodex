package io.github.stream29.kodex.agentsession.sqlite

import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.utils.sqlite.SqliteConnection

/** Called under the repository's connection mutex. Never changes a database's schema. */
internal class SqliteAgentRecords(private val db: SqliteConnection) {
    fun requireRoot(rootAgentId: AgentId): StoredAgent {
        val record = get(rootAgentId)
        require(record != null && record.parentAgentId == null) {
            if (record == null) "Session $rootAgentId does not exist."
            else "Agent $rootAgentId is a child agent, not a root Session."
        }
        return record
    }

    fun idsInSession(rootAgentId: AgentId): List<AgentId> = db.query(
        "SELECT agent_id FROM agents WHERE root_agent_id = ?",
        listOf(rootAgentId.value.toLong()),
    ).map { it.single().toAgentId() }

    fun get(agentId: AgentId): StoredAgent? = db.query(
        "SELECT agent_id, root_agent_id, parent_agent_id, completed FROM agents WHERE agent_id = ?",
        listOf(agentId.value.toLong()),
    ).singleOrNull()?.toAgentRecord()

    fun createRoot(): AgentId {
        val nextId = db.query(
            "SELECT coalesce((SELECT seq FROM sqlite_sequence WHERE name = 'agents'), 0) + 1",
        ).single().single() as Long
        check(nextId in 0L..Int.MAX_VALUE.toLong()) { "Agent ID space exhausted: $nextId" }
        db.execute(
            "INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES (?, ?, NULL)",
            listOf(nextId, nextId),
        )
        db.execute("INSERT INTO session_catalog_view(root_agent_id) VALUES (?)", listOf(nextId))
        return AgentId(nextId.toInt())
    }

    fun archiveRoot(rootAgentId: AgentId, archived: Boolean): Boolean {
        val requested = if (archived) 1L else 0L
        db.execute(
            "UPDATE agents SET completed = ? WHERE agent_id = ? AND parent_agent_id IS NULL AND completed != ?",
            listOf(requested, rootAgentId.value.toLong(), requested),
        )
        return db.changes() != 0
    }

    fun createChild(parentAgentId: AgentId): StoredAgent {
        val row = db.query(
            """INSERT INTO agents(root_agent_id, parent_agent_id)
                SELECT root_agent_id, agent_id FROM agents WHERE agent_id = ?
                RETURNING agent_id, root_agent_id, parent_agent_id, completed""",
            listOf(parentAgentId.value.toLong()),
        ).singleOrNull()
        return requireNotNull(row) { "Parent Agent $parentAgentId does not exist." }.toAgentRecord()
    }

    fun discardUninitializedChild(agentId: AgentId): AgentId? {
        return db.query(
            """DELETE FROM agents AS target
                WHERE target.agent_id = ? AND target.parent_agent_id IS NOT NULL AND target.completed = 0
                    AND NOT EXISTS (SELECT 1 FROM agent_commits AS c WHERE c.agent_id = target.agent_id)
                    AND NOT EXISTS (SELECT 1 FROM agents AS child WHERE child.parent_agent_id = target.agent_id)
                RETURNING root_agent_id""",
            listOf(agentId.value.toLong()),
        ).singleOrNull()?.single()?.toAgentId()
    }

    fun markChildCompleted(agentId: AgentId): AgentId? {
        return db.query(
            """UPDATE agents SET completed = 1
                WHERE agent_id = ? AND parent_agent_id IS NOT NULL AND completed = 0
                RETURNING parent_agent_id""",
            listOf(agentId.value.toLong()),
        ).singleOrNull()?.single()?.toAgentId()
    }
}

private fun Any?.toAgentId(): AgentId = AgentId((this as Long).toInt())

private fun List<Any?>.toAgentRecord(): StoredAgent = StoredAgent(
    agentId = this[0].toAgentId(),
    rootAgentId = this[1].toAgentId(),
    parentAgentId = this[2]?.toAgentId(),
    completed = this[3] == 1L,
)
