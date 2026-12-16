package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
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
                       a.root_agent_id,
                       ?::integer AS head_index,
                       (a.parent_agent_id IS NULL) AS is_root,
                       rs.archived_at AS root_archived_at,
                       (a.parent_agent_id IS NULL AND EXISTS (
                           SELECT 1 FROM schedules sc WHERE sc.root_agent_id = rs.root_agent_id
                       )) AS root_has_schedule
                FROM agents a
                LEFT JOIN sessions rs ON rs.root_agent_id = a.agent_id AND a.parent_agent_id IS NULL
                WHERE a.agent_id = ?
            ), args AS (
                SELECT ?::integer[] AS running, ?::boolean AS include_completed,
                       ?::boolean AS include_children, ?::integer AS idle_limit
            ), children AS (
                SELECT a.agent_id,
                       (
                           NOT a.has_pending_ask
                           AND NOT (a.agent_id = ANY(args.running))
                           AND a.frontier_kind NOT IN ('await_pending', 'error')
                       ) AS tail
                FROM selected CROSS JOIN args JOIN agents a
                    ON a.root_agent_id = selected.root_agent_id AND a.parent_agent_id = selected.agent_id
                WHERE args.include_children AND (args.include_completed OR a.completion_status IS NULL)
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
                   a.root_agent_id,
                   a.parent_agent_id,
                   a.completion_status,
                   a.cwd_environment,
                   a.cwd_path,
                   a.provider_config,
                   s.name,
                   settings.payload_json,
                   activity.created_at,
                   origin.created_at,
                   a.frontier_kind,
                   a.has_pending_ask,
                   (SELECT count(*) FROM children WHERE tail) - (SELECT count(*) FROM ordered_tail),
                   selected.is_root,
                   selected.root_archived_at,
                   selected.root_has_schedule,
                   a.completion_epoch
            FROM selected
            LEFT JOIN chosen ON TRUE
            LEFT JOIN agents a ON a.agent_id = chosen.agent_id
            LEFT JOIN sessions s ON s.root_agent_id = a.agent_id AND a.parent_agent_id IS NULL
            LEFT JOIN LATERAL (
                SELECT payload_json FROM agent_commits
                WHERE agent_id = a.agent_id AND type = ?
                  AND commit_index <= CASE WHEN a.agent_id = selected.agent_id THEN selected.head_index ELSE 2147483647 END
                ORDER BY commit_index DESC, ordinal DESC LIMIT 1
            ) settings ON a.parent_agent_id IS NOT NULL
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
            statement.setString(7, AgentCommitType.SettingsSnapshot.wireName)
            statement.executeQuery().use result@{ rows ->
                if (!rows.next()) return@result null
                val children = mutableListOf<StoredAgentSummary>()
                var parent: StoredAgentSummary? = null
                var selected: StoredAgentSummary? = null
                val hidden = rows.getLong(14).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val selectedIsRoot = rows.getBoolean(15)
                val rootArchivedAt = rows.getObject(16, OffsetDateTime::class.java)?.toInstant()?.let {
                    Instant.fromEpochSeconds(it.epochSecond, it.nano)
                }
                val rootHasSchedule = rows.getBoolean(17)
                val selectedSessionLifecycle = if (selectedIsRoot) {
                    SessionLifecycle.fromFacts(rootArchivedAt, rootHasSchedule)
                } else {
                    null
                }
                do {
                    val id = rows.getInt(1)
                    if (rows.wasNull()) continue
                    val parentId = rows.getInt(3).let { if (rows.wasNull()) null else AgentId(it) }
                    val updatedAt = rows.getObject(10, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    val createdAt = rows.getObject(11, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    val summary = StoredAgentSummary(
                        identity = StoredAgent(
                            AgentId(id),
                            AgentId(rows.getInt(2)),
                            parentId,
                            rows.getString(4)?.let(AgentCompletionOutcome::fromWireName),
                            rows.getLong(18),
                        ),
                        name = if (parentId == null) {
                            rows.getString(8)?.takeIf(String::isNotBlank)
                        } else {
                            rows.getString(9)?.let {
                                (AgentCommitType.SettingsSnapshot.decodePayloadJson(it) as KodexAgentSettings).name
                            }
                        },
                        cwd = AgentCwd(rows.getString(5), rows.getString(6)),
                        providerConfig = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(7)),
                        updatedAt = updatedAt,
                        createdAt = createdAt,
                        frontierKind = ExecutionFrontierKind.fromWireName(rows.getString(12)),
                        hasPendingAsk = rows.getBoolean(13),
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
