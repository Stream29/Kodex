package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.identity.AgentAction

import io.github.stream29.kodex.agentstorage.postgres.agentScopeSql
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.agentstorage.postgres.bindAgentScope

import io.github.stream29.kodex.agentstorage.postgres.pendingAskSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.rootAgentIdSql

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfigSerializer
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.Instant

private fun Connection.hasSubagentDirectory(): Boolean = createStatement().use { statement ->
    statement.executeQuery(
        "SELECT pg_catalog.has_table_privilege(pg_catalog.to_regclass('subagent_directory'), 'SELECT')",
    ).use { it.next() && it.getBoolean(1) }
}

// Unmodified v20 with a non-owner backend: no persistent count or waiting index.
// Read only the two indexed boundaries per child, never the full history frontier.
private const val LegacyChildren = """
    legacy_children AS MATERIALIZED (
        SELECT a.agent_id, a.parent_agent_id,
               (SELECT created_at FROM agent_commits WHERE agent_id = a.agent_id
                ORDER BY commit_index DESC, part_index DESC LIMIT 1) AS activity_at,
               (SELECT COALESCE(bool_and(COALESCE(item->>'type', '') IN ('await_event', 'spawn_terminal_await')), FALSE)
                FROM (SELECT payload FROM agent_commits
                      WHERE agent_id = a.agent_id AND commit_type = 'Snapshot.PendingTools'
                      ORDER BY commit_index DESC, part_index DESC LIMIT 1) latest
                CROSS JOIN LATERAL jsonb_array_elements(latest.payload->'items') item) AS awaiting
        FROM agents a WHERE a.parent_agent_id = (SELECT agent_id FROM selected)
    ),
"""

private fun childCandidates(indexed: Boolean, limit: Int?, runningCount: Int): String {
    val directory = if (indexed) "subagent_directory" else "legacy_children"
    // The non-waiting prefix can lose at most |R| rows to live leases. Only this
    // bounded prefix is filtered and re-sorted; waiting children are never capped.
    val prefix = when (limit) {
        null -> "ALL"
        0 -> "0"
        else -> (limit.toLong() + runningCount).toString()
    }
    // Seek to the start of the parent's contiguous range. With stale statistics,
    // equality alone can lead to a bitmap scan + sort of every sibling. A short
    // range may spill into the next parent; discard those IDs before hydration.
    val seek = if (indexed && limit != null) ">=" else "="
    return """
        ${if (indexed) "" else LegacyChildren}
        required AS MATERIALIZED (
            SELECT d.agent_id FROM $directory d
            WHERE d.parent_agent_id = (SELECT agent_id FROM selected) AND d.awaiting
            UNION
            SELECT live.agent_id FROM unnest(?::integer[]) r(id)
            CROSS JOIN LATERAL (
                SELECT agent_id FROM agents WHERE agent_id = r.id
                    AND parent_agent_id = (SELECT agent_id FROM selected) LIMIT 1
            ) live
        ), prefix AS MATERIALIZED (
            SELECT parent_agent_id, agent_id, activity_at FROM $directory
            WHERE parent_agent_id $seek (SELECT agent_id FROM selected) AND NOT awaiting
            ORDER BY parent_agent_id, activity_at DESC NULLS LAST, agent_id DESC LIMIT $prefix
        ), chosen AS MATERIALIZED (
            SELECT agent_id FROM required
            UNION ALL
            (SELECT agent_id FROM prefix
             WHERE parent_agent_id = (SELECT agent_id FROM selected) AND agent_id NOT IN (SELECT agent_id FROM required)
             ORDER BY activity_at DESC NULLS LAST, agent_id DESC LIMIT ${limit ?: "ALL"})
        )
    """.trimIndent()
}

internal fun JdbcTransaction.readAgentNeighborhood(
    agentId: AgentId,
    includeCompleted: Boolean,
    completedLimit: Int?,
    running: Set<AgentId>,
    includeChildren: Boolean,
    selectedHead: Long = Long.MAX_VALUE,
): AgentNeighborhood? {
    require(completedLimit == null || completedLimit >= 0) { "completedLimit must not be negative: $completedLimit" }
    val jdbc = connection.connection as Connection
    val indexed = includeChildren && jdbc.hasSubagentDirectory()
    val candidates = if (includeChildren) {
        childCandidates(indexed, if (includeCompleted) completedLimit else 0, running.size)
    } else {
        """chosen AS (
            SELECT agent_id FROM selected
            UNION ALL SELECT parent_agent_id FROM selected WHERE parent_agent_id IS NOT NULL
        )"""
    }
    val hidden = when {
        !includeChildren || !includeCompleted || completedLimit == null -> "0"
        indexed -> "(SELECT child_count FROM subagent_directory WHERE agent_id = (SELECT agent_id FROM selected)) - (SELECT count(*) FROM chosen)"
        else -> "(SELECT count(*) FROM legacy_children) - (SELECT count(*) FROM chosen)"
    }
    val ids = if (includeChildren) jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray()) else null
    try {
        // require_agent_owner enforces one immutable owner per tree. Scope the seed before
        // counting or limiting its children; the directory itself carries no ownership columns.
        return jdbc.prepareStatement(
            """
            WITH selected AS MATERIALIZED (
                SELECT a.agent_id,
                       ${rootAgentIdSql("a.agent_id")} AS root_agent_id,
                       a.parent_agent_id,
                       ?::bigint AS head_index,
                       (a.parent_agent_id IS NULL) AS is_root,
                       a.archived_at AS root_archived_at,
                       a.session_type,
                       a.cwd_environment,
                       a.cwd_path
                FROM agents a
                WHERE a.agent_id = ? AND ${agentScopeSql("a")}
            ), $candidates
            SELECT a.agent_id,
                   selected.root_agent_id,
                   a.parent_agent_id,
                   a.cwd_environment,
                   a.cwd_path,
                   a.provider_config,
                   a.name,
                   (SELECT created_at FROM agent_commits
                    WHERE agent_id = a.agent_id AND commit_index <= boundary.head_index
                    ORDER BY commit_index DESC, part_index DESC LIMIT 1) AS row_updated_at,
                   origin.created_at,
                   ${pendingAskSql("a.agent_id", "boundary.head_index")},
                   $hidden AS hidden_completed_count,
                   selected.is_root,
                   selected.root_archived_at,
                   selected.session_type,
                   selected.cwd_environment AS selected_cwd_environment,
                   selected.cwd_path AS selected_cwd_path,
                   agent_state.*
            FROM selected
            LEFT JOIN chosen ON TRUE
            LEFT JOIN LATERAL (SELECT * FROM agents WHERE agent_id = chosen.agent_id LIMIT 1) a ON TRUE
            CROSS JOIN LATERAL (
                SELECT CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index
                            ELSE 9223372036854775807::bigint END AS head_index
            ) boundary
            ${agentStateJoinSql("a.agent_id", "boundary.head_index")}
            LEFT JOIN LATERAL (
                SELECT created_at FROM agent_commits
                WHERE agent_id = a.agent_id
                  AND commit_index <= boundary.head_index
                ORDER BY commit_index ASC, part_index ASC LIMIT 1
            ) origin ON TRUE
            ORDER BY row_updated_at DESC NULLS LAST, a.agent_id DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, selectedHead)
            statement.setInt(2, agentId.value)
            val next = statement.bindAgentScope(3, AgentAction.History)
            if (ids != null) statement.setArray(next, ids)
            statement.executeQuery().use result@{ rows ->
                if (!rows.next()) return@result null
                val children = mutableListOf<StoredAgentSummary>()
                var parent: StoredAgentSummary? = null
                var selected: StoredAgentSummary? = null
                val hidden = rows.getLong(11).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val selectedIsRoot = rows.getBoolean(12)
                val rootArchivedAt = rows.getObject(13, OffsetDateTime::class.java)?.toInstant()?.let {
                    Instant.fromEpochSeconds(it.epochSecond, it.nano)
                }
                val selectedSessionLifecycle = if (selectedIsRoot) {
                    PostgresSessionType.fromWireName(rows.getString(14)).rootLifecycle(rootArchivedAt)
                } else {
                    null
                }
                val selectedCwd = AgentCwd(rows.getString(15), rows.getString(16))
                do {
                    val id = rows.getInt(1)
                    if (rows.wasNull()) continue
                    val parentId = rows.getInt(3).let { if (rows.wasNull()) null else AgentId(it) }
                    val updatedAt = rows.getObject(8, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    val createdAt = rows.getObject(9, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    val summary = StoredAgentSummary(
                        identity = StoredAgent(
                            AgentId(id),
                            AgentId(rows.getInt(2)),
                            parentId,
                        ),
                        name = rows.getString(7)?.takeIf(String::isNotBlank),
                        cwd = AgentCwd(rows.getString(4), rows.getString(5)),
                        providerConfig = OpenAiJsonCodec.decodeFromString(RecordedLlmConfigSerializer, rows.getString(6)),
                        updatedAt = updatedAt,
                        createdAt = createdAt,
                        state = rows.agentState(),
                        hasPendingAsk = rows.getBoolean(10),
                    )
                    when {
                        id == agentId.value -> selected = summary
                        parentId == agentId -> children += summary
                        else -> parent = summary
                    }
                } while (rows.next())
                AgentNeighborhood(
                    children = children,
                    parent = parent,
                    hiddenCompletedCount = hidden,
                    selectedCwd = selectedCwd,
                    selected = selected,
                    selectedSessionLifecycle = selectedSessionLifecycle,
                )
            }
        }
    } finally {
        ids?.free()
    }
}
