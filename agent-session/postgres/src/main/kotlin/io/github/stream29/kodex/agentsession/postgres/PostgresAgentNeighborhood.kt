package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.toKotlinInstant

internal fun JdbcTransaction.readAgentNeighborhood(
    agentId: AgentId,
    includeArchived: Boolean,
    idleLimit: Int?,
    running: Set<AgentId>,
    metadataOnly: Boolean,
): AgentNeighborhood? {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
        """
        WITH selected AS (
            SELECT agent_id, parent_agent_id, root_agent_id FROM agents WHERE agent_id = ?
        ), args AS (
            SELECT ?::integer[] AS running, ?::boolean AS include_archived,
                   ?::boolean AS metadata_only, ?::integer AS idle_limit
        ), children AS (
            SELECT a.agent_id, a.completion_status IS NOT NULL AND NOT (a.agent_id = ANY(args.running)) AS tail
            FROM selected CROSS JOIN args JOIN agents a
                ON a.root_agent_id = selected.root_agent_id AND a.parent_agent_id = selected.agent_id
            WHERE NOT args.metadata_only AND (args.include_archived OR a.completion_status IS NULL)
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
            UNION ALL SELECT selected.agent_id FROM selected CROSS JOIN args WHERE args.metadata_only
        )
        SELECT a.agent_id, a.root_agent_id, a.parent_agent_id, a.completion_status,
               a.cwd_environment, a.cwd_path, a.provider_config, s.name, settings.payload_json, activity.created_at,
               origin.created_at, (SELECT count(*) FROM children WHERE tail) - (SELECT count(*) FROM ordered_tail)
        FROM agents selected
        LEFT JOIN chosen ON TRUE
        LEFT JOIN agents a ON a.agent_id = chosen.agent_id
        LEFT JOIN sessions s ON s.root_agent_id = a.agent_id AND a.parent_agent_id IS NULL
        LEFT JOIN LATERAL (
            SELECT payload_json FROM agent_commits
            WHERE agent_id = a.agent_id AND type = ?
            ORDER BY commit_index DESC, ordinal DESC LIMIT 1
        ) settings ON a.parent_agent_id IS NOT NULL
        LEFT JOIN LATERAL (
            SELECT created_at FROM agent_commits
            WHERE agent_id = a.agent_id
            ORDER BY commit_index DESC, ordinal DESC LIMIT 1
        ) activity ON TRUE
        LEFT JOIN LATERAL (
            SELECT created_at FROM agent_commits
            WHERE agent_id = a.agent_id
            ORDER BY commit_index ASC, ordinal ASC LIMIT 1
        ) origin ON TRUE
        WHERE selected.agent_id = ?
        ORDER BY activity.created_at DESC NULLS LAST, a.agent_id DESC
        """.trimIndent(),
    ).use { statement ->
        statement.setInt(1, agentId.value)
        statement.setArray(2, ids)
        statement.setBoolean(3, includeArchived)
        statement.setBoolean(4, metadataOnly)
        if (idleLimit == null) statement.setNull(5, java.sql.Types.INTEGER) else statement.setInt(5, idleLimit)
        statement.setString(6, AgentCommitType.SettingsSnapshot.wireName)
        statement.setInt(7, agentId.value)
        statement.executeQuery().use result@{ rows ->
            if (!rows.next()) return@result null
            val children = mutableListOf<StoredAgentSummary>()
            var parent: StoredAgentSummary? = null
            var selected: StoredAgentSummary? = null
            val hidden = rows.getLong(12).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            do {
                val id = rows.getInt(1)
                if (rows.wasNull()) continue
                val parentId = rows.getInt(3).let { if (rows.wasNull()) null else AgentId(it) }
                val summary = StoredAgentSummary(
                    identity = StoredAgent(AgentId(id), AgentId(rows.getInt(2)), parentId,
                        rows.getString(4)?.let(AgentCompletionOutcome::fromWireName)),
                    name = if (parentId == null) {
                        rows.getString(8)?.takeIf(String::isNotBlank)
                    } else {
                        rows.getString(9)?.let {
                            (AgentCommitType.SettingsSnapshot.decodePayloadJson(it) as KodexAgentSettings).name
                        }
                    },
                    cwd = AgentCwd(rows.getString(5), rows.getString(6)),
                    providerConfig = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(7)),
                    updatedAt = rows.getObject(10, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                    createdAt = rows.getObject(11, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
                )
                when {
                    id == agentId.value -> selected = summary
                    parentId == agentId -> children += summary
                    else -> parent = summary
                }
            } while (rows.next())
            AgentNeighborhood(children, parent, hidden, selected)
        }
        }
    } finally {
        ids.free()
    }
}
