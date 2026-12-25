package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql

import io.github.stream29.kodex.agentstorage.postgres.pendingAskSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.rootAgentIdSql

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.Types
import java.time.OffsetDateTime
import kotlin.time.Instant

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
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            WITH selected AS (
                SELECT a.agent_id,
                       a.parent_agent_id,
                       ?::bigint AS head_index,
                       (a.parent_agent_id IS NULL) AS is_root,
                       a.archived_at AS root_archived_at,
                       a.session_type,
                       a.cwd_environment,
                       a.cwd_path
                FROM agents a
                WHERE a.agent_id = ?
            ), args AS (
                SELECT ?::integer[] AS running, ?::boolean AS include_completed,
                       ?::boolean AS include_children, ?::integer AS completed_limit
            ), child_states AS MATERIALIZED (
                SELECT a.agent_id, agent_history_frontier(a.agent_id) AS phase
                FROM selected CROSS JOIN args CROSS JOIN agents a
                WHERE args.include_children AND a.parent_agent_id = selected.agent_id
            ), children AS (
                SELECT a.agent_id,
                       (NOT (a.agent_id = ANY(args.running)) AND a.phase <> 'await_pending') AS is_completed
                FROM child_states a CROSS JOIN args
            ), ordered_completed AS (
                SELECT c.agent_id,
                       activity.commit_index,
                       activity.created_at AS updated_at
                FROM children c
                LEFT JOIN LATERAL (
                    SELECT commit_index, created_at FROM agent_commits
                    WHERE agent_id = c.agent_id
                    ORDER BY commit_index DESC, part_index DESC LIMIT 1
                ) activity ON TRUE
                WHERE c.is_completed IS TRUE
                  AND (SELECT include_completed AND completed_limit IS DISTINCT FROM 0 FROM args)
                ORDER BY updated_at DESC NULLS LAST, c.agent_id DESC
                LIMIT (SELECT completed_limit FROM args)
            ), chosen AS (
                SELECT agent_id,
                       false AS from_page,
                       NULL::bigint AS page_index,
                       NULL::timestamptz AS page_at
                FROM children
                WHERE is_completed IS NOT TRUE
                UNION ALL
                SELECT agent_id,
                       true AS from_page,
                       commit_index AS page_index,
                       updated_at AS page_at
                FROM ordered_completed
                UNION ALL
                SELECT selected.parent_agent_id,
                       false AS from_page,
                       NULL::bigint AS page_index,
                       NULL::timestamptz AS page_at
                FROM selected CROSS JOIN args
                WHERE NOT args.include_children AND selected.parent_agent_id IS NOT NULL
                UNION ALL
                SELECT selected.agent_id,
                       false AS from_page,
                       NULL::bigint AS page_index,
                       NULL::timestamptz AS page_at
                FROM selected CROSS JOIN args
                WHERE NOT args.include_children
            )
            SELECT a.agent_id,
                   ${rootAgentIdSql("a.agent_id")},
                   a.parent_agent_id,
                   a.cwd_environment,
                   a.cwd_path,
                   a.provider_config,
                   a.name,
                   CASE
                       WHEN chosen.from_page
                           AND (chosen.page_index IS NULL OR chosen.page_index <= boundary.head_index)
                           THEN chosen.page_at
                       ELSE (
                           SELECT created_at
                           FROM agent_commits
                           WHERE agent_id = a.agent_id
                             AND commit_index <= boundary.head_index
                           ORDER BY commit_index DESC, part_index DESC
                           LIMIT 1
                       )
                   END AS row_updated_at,
                   origin.created_at,
                   ${pendingAskSql("a.agent_id", "boundary.head_index")},
                   CASE WHEN (SELECT include_completed FROM args) THEN
                       (SELECT count(*) FROM children WHERE is_completed IS TRUE) - (SELECT count(*) FROM ordered_completed)
                   ELSE 0 END AS hidden_completed_count,
                   selected.is_root,
                   selected.root_archived_at,
                   selected.session_type,
                   selected.cwd_environment AS selected_cwd_environment,
                   selected.cwd_path AS selected_cwd_path,
                   agent_state.*
            FROM selected
            LEFT JOIN chosen ON TRUE
            LEFT JOIN agents a ON a.agent_id = chosen.agent_id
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
            statement.setArray(3, ids)
            statement.setBoolean(4, includeCompleted)
            statement.setBoolean(5, includeChildren)
            if (completedLimit == null) statement.setNull(6, Types.INTEGER) else statement.setInt(6, completedLimit)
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
                        providerConfig = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(6)),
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
        ids.free()
    }
}
