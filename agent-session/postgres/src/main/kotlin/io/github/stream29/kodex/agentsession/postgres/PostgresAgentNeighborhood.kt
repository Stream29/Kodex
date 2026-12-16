package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.completionOutcomeSql

import io.github.stream29.kodex.agentstorage.postgres.pendingAskSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.rootAgentIdSql

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
    idleLimit: Int?,
    running: Set<AgentId>,
    includeChildren: Boolean,
    selectedHead: Int = Int.MAX_VALUE,
): AgentNeighborhood? {
    require(idleLimit == null || idleLimit >= 0) { "idleLimit must not be negative: $idleLimit" }
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            WITH selected AS (
                SELECT a.agent_id,
                       a.parent_agent_id,
                       ?::integer AS head_index,
                       (a.parent_agent_id IS NULL) AS is_root,
                       a.archived_at AS root_archived_at,
                       a.session_type
                FROM agents a
                WHERE a.agent_id = ?
            ), args AS (
                SELECT ?::integer[] AS running, ?::boolean AS include_completed,
                       ?::boolean AS include_children, ?::integer AS idle_limit
            ), children AS (
                SELECT a.agent_id,
                       (
                           NOT ${pendingAskSql("a.agent_id")}
                           AND NOT (a.agent_id = ANY(args.running))
                           AND agent_history_frontier(a.agent_id) NOT IN ('await_pending', 'error')
                       ) AS tail
                FROM selected CROSS JOIN args JOIN agents a
                    ON a.parent_agent_id = selected.agent_id
                WHERE args.include_children AND (args.include_completed OR ${completionOutcomeSql("a.agent_id")} IS NULL)
            ), ordered_tail AS (
                SELECT c.agent_id, activity.created_at AS updated_at
                FROM children c
                LEFT JOIN LATERAL (
                    SELECT created_at FROM agent_commits
                    WHERE agent_id = c.agent_id
                    ORDER BY commit_index DESC, ordinal DESC LIMIT 1
                ) activity ON TRUE
                WHERE c.tail AND (SELECT idle_limit IS DISTINCT FROM 0 FROM args)
                ORDER BY updated_at DESC NULLS LAST, c.agent_id DESC
                LIMIT (SELECT idle_limit FROM args)
            ), chosen AS (
                SELECT agent_id FROM children WHERE NOT tail
                UNION ALL SELECT agent_id FROM ordered_tail
                UNION ALL SELECT parent_agent_id FROM selected WHERE parent_agent_id IS NOT NULL
                UNION ALL SELECT selected.agent_id FROM selected CROSS JOIN args WHERE NOT args.include_children
            )
            SELECT a.agent_id,
                   ${rootAgentIdSql("a.agent_id")},
                   a.parent_agent_id,
                   ${completionOutcomeSql("a.agent_id", "CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index ELSE 2147483647 END")},
                   a.cwd_environment,
                   a.cwd_path,
                   a.provider_config,
                   a.name,
                   activity.created_at,
                   origin.created_at,
                   agent_history_frontier(a.agent_id, CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index ELSE 2147483647 END),
                   ${pendingAskSql("a.agent_id", "CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index ELSE 2147483647 END")},
                   (SELECT count(*) FROM children WHERE tail) - (SELECT count(*) FROM ordered_tail),
                   selected.is_root,
                   selected.root_archived_at,
                   selected.session_type
            FROM selected
            LEFT JOIN chosen ON TRUE
            LEFT JOIN agents a ON a.agent_id = chosen.agent_id
            LEFT JOIN LATERAL (
                SELECT created_at FROM agent_commits
                WHERE agent_id = a.agent_id
                  AND commit_index <= CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index ELSE 2147483647 END
                ORDER BY commit_index DESC, ordinal DESC LIMIT 1
            ) activity ON TRUE
            LEFT JOIN LATERAL (
                SELECT created_at FROM agent_commits
                WHERE agent_id = a.agent_id
                  AND commit_index <= CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index ELSE 2147483647 END
                ORDER BY commit_index ASC, ordinal ASC LIMIT 1
            ) origin ON TRUE
            ORDER BY activity.created_at DESC NULLS LAST, a.agent_id DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setInt(1, selectedHead)
            statement.setInt(2, agentId.value)
            statement.setArray(3, ids)
            statement.setBoolean(4, includeCompleted)
            statement.setBoolean(5, includeChildren)
            if (idleLimit == null) statement.setNull(6, Types.INTEGER) else statement.setInt(6, idleLimit)
            statement.executeQuery().use result@{ rows ->
                if (!rows.next()) return@result null
                val children = mutableListOf<StoredAgentSummary>()
                var parent: StoredAgentSummary? = null
                var selected: StoredAgentSummary? = null
                val hidden = rows.getLong(13).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val selectedIsRoot = rows.getBoolean(14)
                val rootArchivedAt = rows.getObject(15, OffsetDateTime::class.java)?.toInstant()?.let {
                    Instant.fromEpochSeconds(it.epochSecond, it.nano)
                }
                val selectedSessionLifecycle = if (selectedIsRoot) {
                    PostgresSessionType.fromWireName(rows.getString(16)).rootLifecycle(rootArchivedAt)
                } else {
                    null
                }
                do {
                    val id = rows.getInt(1)
                    if (rows.wasNull()) continue
                    val parentId = rows.getInt(3).let { if (rows.wasNull()) null else AgentId(it) }
                    val updatedAt = rows.getObject(9, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    val createdAt = rows.getObject(10, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    val summary = StoredAgentSummary(
                        identity = StoredAgent(
                            AgentId(id),
                            AgentId(rows.getInt(2)),
                            parentId,
                            rows.getString(4)?.let(AgentCompletionOutcome::fromWireName),
                        ),
                        name = rows.getString(8)?.takeIf(String::isNotBlank),
                        cwd = AgentCwd(rows.getString(5), rows.getString(6)),
                        providerConfig = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(7)),
                        updatedAt = updatedAt,
                        createdAt = createdAt,
                        hasError = rows.getString(11) == "error",
                        awaitingEvent = rows.getString(11) == "await_pending",
                        hasPendingAsk = rows.getBoolean(12),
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
                    hiddenIdleCount = hidden,
                    selected = selected,
                    selectedSessionLifecycle = selectedSessionLifecycle,
                )
            }
        }
    } finally {
        ids.free()
    }
}
